// Copyright 2010 Rebel Media
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package io.jenkins.plugins.pagerdutyv2;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Job;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.RunAction2;

/**
 * Stored state for the most recent trigger event.
 *
 * We persist the trigger {@code payload} JSON (and dedup key) so resolve can replay
 * the same body to PagerDuty. The {@code routing_key} is intentionally NOT stored
 * — it is a secret and must be resolved from credentials at send time.
 */
public final class PagerDutyV2RunAction implements RunAction2 {
    private static final Logger LOGGER = Logger.getLogger(PagerDutyV2RunAction.class.getName());

    private transient Run<?, ?> owner;

    /**
     * Set by {@link #readResolve()} when it dropped a legacy body, so that {@link #onLoad} writes the
     * build record again without it.
     */
    private transient boolean legacyBodyDropped;

    private String dedupKey;
    /** JSON-serialized {@code payload} object only — never the full body. */
    private String payloadJson;

    /**
     * Whether the plugin still tracks the incident: until it resolves it or, in a job whose
     * settings never resolve one, until the job recovers. Volatile, because the configuration runs
     * of one matrix build finish on different threads and read each other's records.
     */
    private volatile boolean open = true;

    /**
     * Whether this plugin marked the owning build "keep forever". An open incident is recorded only
     * on the build that triggered it, so build retention must not delete that build before the
     * incident is resolved.
     */
    private boolean keepingOwner;

    /**
     * Whether this plugin marked "keep forever" on the matrix build that the owning configuration
     * run belongs to. Build retention deletes a configuration's run together with that build,
     * whatever the run's own mark says. Configurations with open incidents in the same matrix
     * build share the one mark, and the last of their incidents to close releases it.
     */
    private volatile boolean keepingParent;

    /**
     * Whether the trigger went to the sandbox integration. The incident lives there, so its resolve
     * has to use the same routing key, whatever the job's sandbox setting says by then.
     *
     * <p>Null in a record written before 1.2.0, which did not record it. Those versions resolved
     * with the job's current sandbox setting, so {@link PagerDutyV2Dispatcher#routingKeyThatOpened}
     * still does that for them. Every record written since has the element, so null also marks a
     * record as one that may need migrating.
     */
    private Boolean sandbox;

    /**
     * Legacy field: full trigger body JSON including {@code routing_key}.
     * Persisted by 1.0.0; kept here only so XStream can read those
     * {@code build.xml} files. {@link #readResolve()} moves the payload to
     * {@link #payloadJson} and clears it, and {@link #onLoad} then saves the
     * build so the routing key is gone from disk as well as from memory.
     */
    @Deprecated
    private String triggerBodyJson;

    public PagerDutyV2RunAction(@NonNull String dedupKey, @NonNull String payloadJson) {
        this(dedupKey, payloadJson, false);
    }

    public PagerDutyV2RunAction(@NonNull String dedupKey, @NonNull String payloadJson, boolean sandbox) {
        this.dedupKey = dedupKey;
        this.payloadJson = payloadJson;
        this.open = true;
        this.sandbox = sandbox;
    }

    @Override
    public void onAttached(Run<?, ?> r) {
        this.owner = r;
    }

    @Override
    public void onLoad(Run<?, ?> r) {
        this.owner = r;
        if (legacyBodyDropped) {
            // Until the build is saved, its build.xml still holds the routing key that 1.0.0
            // wrote, and nothing else would save an old, finished build again.
            legacyBodyDropped = false;
            try {
                r.save();
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not rewrite " + r + " to remove the routing key 1.0.0 stored", e);
            }
        }
        if (open && sandbox == null && !keepingOwner && keepMarkIsItsOwn(r)) {
            // Opened before 1.2.0, which did not keep the build that opened an incident. Build
            // retention loads a build before it checks whether the build is kept, so keeping it
            // here still saves the only record of the incident. Only the build itself, though:
            // this runs while Jenkins holds the job's builds locked for loading, and looking at
            // any other build, a matrix build or a downstream job's, could load it and deadlock
            // with a thread that is loading that one.
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                keepOwner(r);
            }
        }
    }

    /**
     * Whether {@code r.isKeepLog()} reads only {@code r}'s own mark. For a freestyle or matrix
     * build it also looks at the builds of every downstream job that keeps its dependencies.
     */
    private static boolean keepMarkIsItsOwn(@NonNull Run<?, ?> r) {
        if (r instanceof AbstractBuild<?, ?> build) {
            for (AbstractProject<?, ?> downstream : build.getParent().getDownstreamProjects()) {
                if (downstream.isKeepDependencies()) {
                    return false;
                }
            }
        }
        return true;
    }

    public @NonNull String getDedupKey() {
        return dedupKey;
    }

    public @NonNull String getPayloadJson() {
        return payloadJson;
    }

    public @CheckForNull Run<?, ?> getOwner() {
        return owner;
    }

    public boolean isOpen() {
        return open;
    }

    public boolean isSandbox() {
        return Boolean.TRUE.equals(sandbox);
    }

    /** Whether the record says which integration the trigger went to; false for one from before 1.2.0. */
    boolean recordsWhichKeyOpenedIt() {
        return sandbox != null;
    }

    public void markResolved() {
        this.open = false;
    }

    /**
     * Stops tracking the incident without resolving it, for a job whose settings never resolve
     * one. The incident is left to PagerDuty, and the job's next trigger opens a new one.
     */
    void stopTracking() {
        this.open = false;
    }

    /**
     * Keeps the owning build out of build retention while its incident is open, and in a matrix
     * job the matrix build it belongs to as well. A build that is already kept is left alone, and
     * so is not released again later.
     */
    void keepOwnerWhileOpen() {
        Run<?, ?> r = owner;
        if (r == null) {
            return;
        }
        // As SYSTEM: the build may run as a user who cannot change "keep forever" themselves.
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            AbstractBuild<?, ?> parent = parentBuildOf(r);
            if (parent != null && !keepingParent) {
                synchronized (parent) {
                    // Kept already: either by someone else, which is left alone, or by this plugin
                    // for another configuration's incident, whose mark this one shares.
                    keepingParent = parent.isKeepLog() ? anotherRecordKeeps(parent, r) : keep(parent, true);
                }
            }
            // Handled after the parent, so that the save keepLog makes records both marks.
            keepOwner(r);
        }
    }

    /**
     * Marks the owning build "keep forever" unless someone has marked it already. A build kept only
     * because a downstream build depends on it, which canToggleLogKeep tells apart, is marked all
     * the same: that hold ends when the downstream build goes. Runs as SYSTEM, see the callers.
     */
    private void keepOwner(@NonNull Run<?, ?> r) {
        if (!r.isKeepLog() || !r.canToggleLogKeep()) {
            keepingOwner = true; // before keepLog, whose save is what records it
            if (!keep(r, true)) {
                keepingOwner = false;
            }
        }
    }

    /** Hands the owning build, and its matrix build, back to build retention if this plugin kept them. */
    void stopKeepingOwner() {
        Run<?, ?> r = owner;
        if (r == null) {
            return;
        }
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            if (keepingOwner) {
                keepingOwner = false;
                keep(r, false);
            }
            if (keepingParent) {
                keepingParent = false;
                AbstractBuild<?, ?> parent = parentBuildOf(r);
                if (parent != null) {
                    synchronized (parent) {
                        if (!anotherRecordKeeps(parent, r)) {
                            keep(parent, false);
                        }
                    }
                }
            }
        }
    }

    /** Sets or clears "keep forever" on {@code r}, saving it. Whether that worked. */
    private static boolean keep(@NonNull Run<?, ?> r, boolean keep) {
        try {
            r.keepLog(keep);
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(
                    Level.WARNING,
                    keep
                            ? "Could not keep " + r + " while its PagerDuty incident is open"
                            : "Could not release " + r + " to build retention",
                    e);
            return false;
        }
    }

    /** The matrix build that {@code r} is a configuration run of; null for any other build. */
    private static @CheckForNull AbstractBuild<?, ?> parentBuildOf(@NonNull Run<?, ?> r) {
        if (r instanceof AbstractBuild<?, ?> build) {
            AbstractBuild<?, ?> root = build.getRootBuild();
            if (root != null && root != build) {
                return root;
            }
        }
        return null;
    }

    /**
     * Whether an open record on another configuration run of {@code parent} shares this plugin's
     * mark on it. The configurations are the child jobs of the parent's job, and their runs carry
     * the parent's number.
     */
    private static boolean anotherRecordKeeps(@NonNull AbstractBuild<?, ?> parent, @NonNull Run<?, ?> except) {
        if (!(parent.getParent() instanceof ItemGroup<?> configurations)) {
            return false;
        }
        for (Item item : configurations.getItems()) {
            if (!(item instanceof Job<?, ?> configuration) || configuration == except.getParent()) {
                continue;
            }
            Run<?, ?> sibling = configuration.getBuildByNumber(parent.getNumber());
            if (sibling == null) {
                continue;
            }
            for (PagerDutyV2RunAction record : sibling.getActions(PagerDutyV2RunAction.class)) {
                if (record.open && record.keepingParent) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Migrate legacy {@code triggerBodyJson} (which contained the routing key)
     * into {@link #payloadJson} (payload only) on load.
     */
    @SuppressWarnings("deprecation")
    protected Object readResolve() {
        if (triggerBodyJson != null) {
            if (payloadJson == null) {
                payloadJson = LegacyBodyMigrator.extractPayload(triggerBodyJson);
            }
            triggerBodyJson = null;
            legacyBodyDropped = true;
        }
        return this;
    }

    @Override
    public @CheckForNull String getIconFileName() {
        return null; // hidden
    }

    @Override
    public @CheckForNull String getDisplayName() {
        return null; // hidden
    }

    @Override
    public @CheckForNull String getUrlName() {
        return null; // hidden
    }
}
