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

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Extension;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * Pipeline step:
 *   pagerDutyV2(action: 'trigger'|'resolve', severity: 'critical')
 *
 * Payload replay:
 * - action='trigger' stores the payload JSON on the current build (no routing key persisted)
 * - action='resolve' finds the most recent open action and replays the stored payload with
 *   event_action=resolve, injecting the freshly-resolved routing key at send time
 */
public final class PagerDutyV2Step extends Step {

    // Lists, each starting with the step's default, because the Pipeline Syntax page lists them in
    // this order and starts a new step on the first. A Set.of would reorder them every time Jenkins
    // starts.
    static final List<String> VALID_ACTIONS = List.of("trigger", "resolve");
    static final List<String> VALID_SEVERITIES = PayloadBuilder.SEVERITIES;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String action = "trigger";
    private String severity = "critical";

    @DataBoundConstructor
    public PagerDutyV2Step() {}

    public @NonNull String getAction() {
        return action;
    }

    @DataBoundSetter
    public void setAction(String action) {
        if (action != null && !action.isBlank()) {
            this.action = action.trim().toLowerCase(Locale.ROOT);
        }
    }

    public @NonNull String getSeverity() {
        return severity;
    }

    @DataBoundSetter
    public void setSeverity(String severity) {
        if (severity != null && !severity.isBlank()) {
            this.severity = severity.trim().toLowerCase(Locale.ROOT);
        }
    }

    @Override
    public StepExecution start(StepContext context) {
        return new Execution(this, context);
    }

    /**
     * Sends the event on a background thread, so the pipeline is not blocked while PagerDuty is
     * contacted. A trigger stores its payload on the current build; a resolve replays the most
     * recent open trigger.
     */
    public static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
        private static final long serialVersionUID = 1L;
        private final String action;
        private final String severity;

        protected Execution(PagerDutyV2Step step, StepContext context) {
            super(context);
            this.action = step != null ? step.getAction() : "trigger";
            this.severity = step != null ? step.getSeverity() : "critical";
        }

        @Override
        protected Void run() throws Exception {
            Run<?, ?> run = getContext().get(Run.class);
            TaskListener listener = getContext().get(TaskListener.class);
            EnvVars env = getContext().get(EnvVars.class);

            if (run == null || listener == null || env == null) {
                throw new IllegalStateException("Missing required Jenkins context (run/listener/env).");
            }
            // Checked first, so that a mistyped step fails the build whether or not PagerDuty is
            // turned on or configured at the moment.
            if (!VALID_ACTIONS.contains(action)) {
                throw new IllegalArgumentException("Unsupported action: " + action + " (expected trigger|resolve)");
            }
            if ("trigger".equals(action) && !VALID_SEVERITIES.contains(severity)) {
                throw new IllegalArgumentException(
                        "Unsupported severity: " + severity + " (expected critical|error|warning|info)");
            }

            PagerDutyV2GlobalConfiguration cfg = PagerDutyV2GlobalConfiguration.get();
            if (cfg.isDisabled()) {
                listener.getLogger().println("[pagerduty-v2] PagerDuty is disabled in system configuration; skipping.");
                return null;
            }

            PagerDutyV2Client client = new PagerDutyV2Client(cfg.getEndpointUrl());
            // As in the post-build action: builds of a job that finish together take turns, and a
            // Pipeline job runs concurrent builds unless told otherwise. Aborting a build that waits
            // for its turn ends the wait.
            ReentrantLock lock = PagerDutyV2Dispatcher.lockFor(run);
            lock.lockInterruptibly();
            try {
                if ("trigger".equals(action)) {
                    trigger(run, env, listener, cfg, client);
                } else {
                    resolve(run, listener, cfg, client);
                }
            } finally {
                lock.unlock();
            }
            return null;
        }

        private void trigger(
                Run<?, ?> run,
                EnvVars env,
                TaskListener listener,
                PagerDutyV2GlobalConfiguration cfg,
                PagerDutyV2Client client)
                throws IOException {
            Secret rkSecret = cfg.resolveRoutingKey();
            if (rkSecret == null) {
                listener.getLogger().println("[pagerduty-v2] No routing key credential configured; skipping.");
                return;
            }
            // As with the post-build action: one incident at a time. A second trigger would open a
            // second incident that only a second resolve could close.
            PagerDutyV2RunAction alreadyOpen =
                    PagerDutyV2Dispatcher.findMostRecentOpenAction(PagerDutyV2Dispatcher.newestBuildOf(run));
            if (alreadyOpen != null) {
                listener.getLogger()
                        .println("[pagerduty-v2] Open incident already exists (dedup_key=" + alreadyOpen.getDedupKey()
                                + "); not triggering again.");
                return;
            }

            String dedupKey = PayloadBuilder.dedupKey(run);
            Map<String, Object> payload = PayloadBuilder.buildPayload(env, severity);
            Map<String, Object> body = PayloadBuilder.buildBody(rkSecret.getPlainText(), "trigger", dedupKey, payload);

            client.postEvent(body);

            String payloadJson = MAPPER.writeValueAsString(payload);
            PagerDutyV2RunAction triggered = new PagerDutyV2RunAction(dedupKey, payloadJson);
            run.addAction(triggered);
            triggered.keepOwnerWhileOpen();
            run.save();

            listener.getLogger().println("[pagerduty-v2] Trigger sent (dedup_key=" + dedupKey + ")");
        }

        private static void resolve(
                Run<?, ?> run, TaskListener listener, PagerDutyV2GlobalConfiguration cfg, PagerDutyV2Client client)
                throws IOException {
            PagerDutyV2RunAction openAction = PagerDutyV2Dispatcher.findMostRecentOpenAction(run);
            if (openAction == null) {
                listener.getLogger().println("[pagerduty-v2] No open incident found; nothing to resolve.");
                return;
            }

            // The step triggers with the primary key only, but the resolve follows whatever key the
            // incident's trigger recorded, exactly as the post-build action does. So it needs that
            // key, and not the primary one.
            Secret resolveKey = PagerDutyV2Dispatcher.routingKeyThatOpened(openAction, cfg, false);
            if (resolveKey == null) {
                PagerDutyV2Dispatcher.logResolveKeyMissing(openAction, listener);
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> storedPayload = MAPPER.readValue(openAction.getPayloadJson(), Map.class);
            PayloadBuilder.removeCredentials(storedPayload);
            Map<String, Object> resolveBody = PayloadBuilder.buildBody(
                    resolveKey.getPlainText(), "resolve", openAction.getDedupKey(), storedPayload);

            client.postEvent(resolveBody);

            openAction.markResolved();
            openAction.stopKeepingOwner();
            Run<?, ?> owner = openAction.getOwner();
            if (owner != null) {
                owner.save();
            } else {
                run.save();
            }

            listener.getLogger().println("[pagerduty-v2] Resolve sent (dedup_key=" + openAction.getDedupKey() + ")");
        }
    }

    /**
     * Registers the {@code pagerDutyV2} pipeline step and validates its {@code action} and {@code
     * severity} arguments. Optional, so the plugin still loads when Pipeline is not installed.
     */
    @Extension(optional = true)
    @Symbol("pagerDutyV2")
    public static final class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "pagerDutyV2";
        }

        @Override
        public String getDisplayName() {
            return "Send PagerDuty Events API v2 (trigger/resolve)";
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class, EnvVars.class);
        }

        public ListBoxModel doFillActionItems() {
            ListBoxModel m = new ListBoxModel();
            for (String a : VALID_ACTIONS) {
                m.add(a, a);
            }
            return m;
        }

        public ListBoxModel doFillSeverityItems() {
            ListBoxModel m = new ListBoxModel();
            for (String s : VALID_SEVERITIES) {
                m.add(s, s);
            }
            return m;
        }

        public FormValidation doCheckAction(@QueryParameter String value) {
            if (value == null || value.isBlank()) {
                return FormValidation.error("Action is required.");
            }
            if (!VALID_ACTIONS.contains(value.trim().toLowerCase(Locale.ROOT))) {
                return FormValidation.error("Action must be one of: trigger, resolve.");
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckSeverity(@QueryParameter String value) {
            if (value == null || value.isBlank()) {
                return FormValidation.ok();
            }
            if (!VALID_SEVERITIES.contains(value.trim().toLowerCase(Locale.ROOT))) {
                return FormValidation.error("Severity must be one of: critical, error, warning, info.");
            }
            return FormValidation.ok();
        }
    }
}
