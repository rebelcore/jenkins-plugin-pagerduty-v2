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
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.console.ConsoleNote;
import hudson.model.Job;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.Secret;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Shared trigger/resolve decision + send logic, used by both the post-build
 * publisher path ({@link PagerDutyV2Notifier#perform}) and the
 * controller-side {@link PagerDutyV2RunListener} fallback that handles cases
 * where publishers can't run (e.g. agent disconnected, workspace gone).
 *
 * <p>Pure function of {@link Run} state — does not require {@code FilePath},
 * {@code Launcher}, or any agent-side resource.</p>
 */
final class PagerDutyV2Dispatcher {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int FAILURE_SIGNATURE_SCAN_LINES = 300;
    private static final int FAILURE_SIGNATURE_SCAN_MAX_CHARS = 12000;
    /** The fewest bytes read from the end of the log for its tail. */
    private static final long MIN_LOG_TAIL_BYTES = 64 * 1024L;

    private PagerDutyV2Dispatcher() {}

    /** Configuration snapshot taken from a {@link PagerDutyV2Notifier} (or built ad-hoc by the listener). */
    static final class Config {
        final String service;
        final String tags;
        final String severityOnFailure;
        final boolean sandboxMode;
        final int consecutiveBuildsBeforeTrigger;
        final boolean triggerOnSuccess;
        final boolean triggerOnFailure;
        final boolean triggerOnUnstable;
        final boolean triggerOnAbort;
        final boolean triggerOnNotBuilt;
        final boolean resolveOnBackToNormal;
        final boolean includeConsoleLogTail;
        final int consoleLogTailLines;
        final boolean useCustomSummary;
        final String customSummary;

        Config(PagerDutyV2Notifier n) {
            this.service = n.getService();
            this.tags = n.getTags();
            this.severityOnFailure = n.getSeverityOnFailure();
            this.sandboxMode = n.isSandboxMode();
            this.consecutiveBuildsBeforeTrigger = n.getConsecutiveBuildsBeforeTrigger();
            this.triggerOnSuccess = n.isTriggerOnSuccess();
            this.triggerOnFailure = n.isTriggerOnFailure();
            this.triggerOnUnstable = n.isTriggerOnUnstable();
            this.triggerOnAbort = n.isTriggerOnAbort();
            this.triggerOnNotBuilt = n.isTriggerOnNotBuilt();
            this.resolveOnBackToNormal = n.isResolveOnBackToNormal();
            this.includeConsoleLogTail = n.isIncludeConsoleLogTail();
            this.consoleLogTailLines = n.getConsoleLogTailLines();
            this.useCustomSummary = n.isUseCustomSummary();
            this.customSummary = n.getCustomSummary();
        }
    }

    /**
     * Run the trigger/resolve decision for {@code run} and dispatch any
     * resulting event to PagerDuty. Marks the run with
     * {@link PagerDutyV2HandledAction} whatever the outcome, including
     * "skipped" cases and a send that fails, so the
     * {@link PagerDutyV2RunListener} fallback does not dispatch it again.
     */
    static void dispatch(
            @NonNull Run<?, ?> run, @NonNull EnvVars env, @NonNull Config c, @NonNull TaskListener listener)
            throws IOException, InterruptedException {
        Result result = run.getResult();
        if (result == null) {
            // A freestyle build has its result before its post-build actions run, so only a Pipeline
            // calling pagerDutyV2Notifier gets here. Its build has no result until something sets
            // one. Reading that as SUCCESS would resolve the incident from the finally block of a
            // failing build, so nothing is sent, but the build log says why.
            listener.getLogger()
                    .println("[pagerduty-v2] The build has no result yet, so there is nothing to send. In a Pipeline, "
                            + "call pagerDutyV2Notifier from a post section or after setting currentBuild.result.");
            return;
        }

        PagerDutyV2GlobalConfiguration cfg = PagerDutyV2GlobalConfiguration.get();
        if (cfg.isDisabled()) {
            listener.getLogger().println("[pagerduty-v2] PagerDuty is disabled in system configuration; skipping.");
            markHandled(run, "disabled");
            return;
        }

        if (c.service == null || c.service.isBlank()) {
            listener.getLogger().println("[pagerduty-v2] Service is required; skipping PagerDuty notification.");
            markHandled(run, "no-service");
            return;
        }

        // One build of a job at a time from here. Looking for an open incident, sending and
        // recording the result would otherwise interleave between builds that finish together, which
        // a Pipeline allows by default: both would open an incident, or one would miss its page
        // while the other's resolve was on its way.
        ReentrantLock lock = lockFor(run);
        lock.lockInterruptibly(); // aborting a build waiting for its turn must not wait for the other's retries
        try {
            decide(run, result, env, c, listener, cfg);
        } finally {
            lock.unlock();
        }
    }

    /** One lock per job, for {@link #dispatch} and the pipeline step. */
    private static final Map<Job<?, ?>, ReentrantLock> JOB_LOCKS = Collections.synchronizedMap(new WeakHashMap<>());

    static @NonNull ReentrantLock lockFor(@NonNull Run<?, ?> run) {
        return JOB_LOCKS.computeIfAbsent(run.getParent(), job -> new ReentrantLock());
    }

    /**
     * The newest build of {@code run}'s job, from which a trigger looks for an open incident: any
     * open incident of the job counts, including one a newer build opened while this one ran.
     */
    static @NonNull Run<?, ?> newestBuildOf(@NonNull Run<?, ?> run) {
        Run<?, ?> last = run.getParent().getLastBuild();
        return last != null && last.getNumber() > run.getNumber() ? last : run;
    }

    private static void decide(
            @NonNull Run<?, ?> run,
            @NonNull Result result,
            @NonNull EnvVars env,
            @NonNull Config c,
            @NonNull TaskListener listener,
            @NonNull PagerDutyV2GlobalConfiguration cfg)
            throws IOException {
        PagerDutyV2Client client = new PagerDutyV2Client(cfg.getEndpointUrl());

        // Both lookups below walk back through the job's history, which loads every build that is
        // not in memory, so each is made only by a branch that needs its answer.
        if (shouldTriggerFor(c, result)) {
            // Counted only as far as the threshold: the whole streak is needed only for an event that
            // is actually sent, and a job failing for a long time would otherwise walk all of it on
            // every build.
            int streak = consecutiveTriggerStreak(c, run, c.consecutiveBuildsBeforeTrigger);
            if (streak < c.consecutiveBuildsBeforeTrigger) {
                listener.getLogger()
                        .println("[pagerduty-v2] Trigger condition met but streak " + streak + "/"
                                + c.consecutiveBuildsBeforeTrigger + " not reached; not triggering yet.");
                markHandled(run, "streak-not-reached");
                return;
            }

            PagerDutyV2RunAction openAction = findMostRecentOpenAction(newestBuildOf(run));
            if (openAction != null) {
                listener.getLogger()
                        .println("[pagerduty-v2] Open incident already exists (dedup_key=" + openAction.getDedupKey()
                                + "); not triggering again.");
                markHandled(run, "open-incident-exists");
                return;
            }

            // The job's sandbox setting picks the integration for a new incident. The choice is
            // recorded on the build, because the resolve has to go to the same integration.
            boolean sandbox = false;
            Secret rkSecret = null;
            if (c.sandboxMode) {
                Secret sandboxKey = cfg.resolveSandboxRoutingKey();
                if (sandboxKey != null) {
                    rkSecret = sandboxKey;
                    sandbox = true;
                    listener.getLogger().println("[pagerduty-v2] Sandbox mode enabled; using sandbox routing key.");
                } else {
                    listener.getLogger()
                            .println("[pagerduty-v2] Sandbox mode enabled but no sandbox routing key configured; "
                                    + "falling back to primary routing key.");
                }
            }
            if (rkSecret == null) {
                rkSecret = cfg.resolveRoutingKey();
            }
            if (rkSecret == null) {
                listener.getLogger().println("[pagerduty-v2] No routing key credential configured; skipping.");
                markHandled(run, "no-routing-key");
                return;
            }

            String dedupKey = PayloadBuilder.dedupKey(run);
            Map<String, Object> payload = PayloadBuilder.buildPayload(env, c.severityOnFailure);

            if (c.useCustomSummary) {
                String s = c.customSummary == null ? "" : c.customSummary.trim();
                if (!s.isEmpty()) {
                    payload.put("summary", s);
                }
            }

            boolean executorDisconnected = !Result.SUCCESS.equals(result) && isExecutorDisconnected(run);
            if (executorDisconnected && !c.useCustomSummary) {
                Object summary = payload.get("summary");
                if (summary instanceof String s && !s.toLowerCase(Locale.ROOT).contains("executor disconnected")) {
                    payload.put("summary", s + " (executor disconnected)");
                }
            }

            payload.put("component", c.service.trim());

            Object cd = payload.get("custom_details");
            if (cd instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> details = (Map<String, Object>) cd;

                if (c.tags != null && !c.tags.trim().isEmpty()) {
                    details.put("tags", c.tags.trim());
                }
                details.put("service", c.service.trim());
                details.put("result", result.toString());
                details.put("consecutive_streak", consecutiveTriggerStreak(c, run, Integer.MAX_VALUE));
                if (executorDisconnected) {
                    details.put("executor_disconnected", true);
                    details.put("failure_reason", "executor_disconnected");
                }

                if (c.includeConsoleLogTail && !Result.SUCCESS.equals(result)) {
                    String logTail = getConsoleLogTail(run, c.consoleLogTailLines, 4000);
                    if (!logTail.isEmpty()) {
                        details.put("console_log_tail", logTail);
                    }
                }
            }

            Map<String, Object> body = PayloadBuilder.buildBody(rkSecret.getPlainText(), "trigger", dedupKey, payload);
            // Marked before sending: when the send fails, the fallback listener must not dispatch,
            // and retry, the same event a second time.
            markHandled(run, "trigger");
            client.postEvent(body);

            String payloadJson = MAPPER.writeValueAsString(payload);
            PagerDutyV2RunAction action = new PagerDutyV2RunAction(dedupKey, payloadJson, sandbox);
            run.addAction(action);
            action.keepOwnerWhileOpen();
            run.save();

            listener.getLogger().println("[pagerduty-v2] Trigger sent (dedup_key=" + dedupKey + ")");
            return;
        }

        if (c.resolveOnBackToNormal && Result.SUCCESS.equals(result)) {
            PagerDutyV2RunAction openAction = findMostRecentOpenAction(run);
            if (openAction != null) {
                Secret rkSecret = routingKeyThatOpened(openAction, cfg, c.sandboxMode);
                if (rkSecret == null) {
                    logResolveKeyMissing(openAction, listener);
                    markHandled(run, "no-routing-key-for-resolve");
                    return;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> storedPayload = MAPPER.readValue(openAction.getPayloadJson(), Map.class);
                PayloadBuilder.removeCredentials(storedPayload);
                Map<String, Object> resolveBody = PayloadBuilder.buildBody(
                        rkSecret.getPlainText(), "resolve", openAction.getDedupKey(), storedPayload);
                markHandled(run, "resolve");
                client.postEvent(resolveBody);
                openAction.markResolved();
                openAction.stopKeepingOwner();
                saveOwner(openAction, run);
                listener.getLogger()
                        .println("[pagerduty-v2] Resolve sent (dedup_key=" + openAction.getDedupKey() + ")");
                return;
            }
        } else if ((!c.resolveOnBackToNormal && Result.SUCCESS.equals(result)) || c.triggerOnSuccess) {
            // This job never resolves an incident: resolving is off, or a SUCCESS triggers rather
            // than resolves. Once the job is back to normal, the incident is left to PagerDuty:
            // tracking it any longer would stop every later trigger of the job, and keep the build
            // that opened it forever. Back to normal is a SUCCESS, as for a job that resolves, so an
            // UNSTABLE or aborted build between two failures still leaves them one incident; for a
            // job that triggers on SUCCESS, it is any build that does not trigger.
            PagerDutyV2RunAction openAction = findMostRecentOpenAction(run);
            if (openAction != null) {
                // Marked first, as in every other branch: if a save below fails, the fallback
                // listener must not decide again, on a record that is no longer open.
                markHandled(run, "left-to-pagerduty");
                openAction.stopTracking();
                openAction.stopKeepingOwner();
                saveOwner(openAction, run);
                listener.getLogger()
                        .println("[pagerduty-v2] This job does not resolve its incidents; leaving the incident"
                                + " (dedup_key=" + openAction.getDedupKey() + ") to PagerDuty, so the next trigger"
                                + " opens a new one.");
                return;
            }
        }

        markHandled(run, "no-action");
    }

    /** Saves the build that holds {@code record}, or {@code run} when that build is not known. */
    private static void saveOwner(@NonNull PagerDutyV2RunAction record, @NonNull Run<?, ?> run) throws IOException {
        Run<?, ?> owner = record.getOwner();
        (owner != null ? owner : run).save();
    }

    /**
     * The routing key the incident's trigger used: the sandbox key if it went to the sandbox
     * integration, the primary key otherwise. Null when that key is no longer configured. A resolve
     * sent with the other key would reach an integration that never saw the incident, which accepts
     * it and drops it, so the incident would stay open while the build said it was resolved.
     *
     * <p>A record from before 1.2.0 does not say which key its trigger used. Those versions chose
     * the key for a resolve exactly as for a trigger, from the job's sandbox setting, falling back to
     * the primary key when no sandbox key was configured, so such a record is resolved the same way.
     *
     * @param jobSandboxMode the job's current sandbox setting; false for the pipeline step, which
     *     only ever triggers with the primary key
     */
    static @CheckForNull Secret routingKeyThatOpened(
            @NonNull PagerDutyV2RunAction open, @NonNull PagerDutyV2GlobalConfiguration cfg, boolean jobSandboxMode) {
        if (!open.recordsWhichKeyOpenedIt()) {
            Secret sandboxKey = jobSandboxMode ? cfg.resolveSandboxRoutingKey() : null;
            return sandboxKey != null ? sandboxKey : cfg.resolveRoutingKey();
        }
        return open.isSandbox() ? cfg.resolveSandboxRoutingKey() : cfg.resolveRoutingKey();
    }

    static void logResolveKeyMissing(@NonNull PagerDutyV2RunAction open, @NonNull TaskListener listener) {
        listener.getLogger()
                .println("[pagerduty-v2] The " + (open.isSandbox() ? "sandbox" : "primary")
                        + " routing key that opened this incident (dedup_key=" + open.getDedupKey()
                        + ") is no longer configured; not resolving it.");
    }

    private static void markHandled(@NonNull Run<?, ?> run, @CheckForNull String reason) {
        if (run.getAction(PagerDutyV2HandledAction.class) == null) {
            run.addAction(new PagerDutyV2HandledAction(reason));
        }
    }

    static boolean shouldTriggerFor(@NonNull Config c, @NonNull Result result) {
        if (Result.SUCCESS.equals(result)) {
            return c.triggerOnSuccess;
        }
        if (Result.FAILURE.equals(result)) {
            return c.triggerOnFailure;
        }
        if (Result.UNSTABLE.equals(result)) {
            return c.triggerOnUnstable;
        }
        if (Result.ABORTED.equals(result)) {
            return c.triggerOnAbort;
        }
        if (Result.NOT_BUILT.equals(result)) {
            return c.triggerOnNotBuilt;
        }
        return false;
    }

    /**
     * How many builds in a row, ending with {@code run}, match the trigger condition, counting no
     * further than {@code limit}. Each build counted may have to be loaded from disk.
     */
    private static int consecutiveTriggerStreak(@NonNull Config c, @NonNull Run<?, ?> run, int limit) {
        int count = 0;
        for (Run<?, ?> r = run; r != null; r = r.getPreviousBuild()) {
            Result res = r.getResult();
            if (res == null || !shouldTriggerFor(c, res)) {
                break;
            }
            if (++count >= limit) {
                break;
            }
        }
        return count;
    }

    /** The newest open incident in the job's history, if any. Also used by the pipeline step. */
    static @CheckForNull PagerDutyV2RunAction findMostRecentOpenAction(@NonNull Run<?, ?> run) {
        for (Run<?, ?> r = run; r != null; r = r.getPreviousBuild()) {
            // A Pipeline can trigger, resolve and trigger again in one build, so a build can hold
            // more than one record. getAction would return only the first, which is resolved; the
            // newest is the last one added.
            List<PagerDutyV2RunAction> records = r.getActions(PagerDutyV2RunAction.class);
            for (int i = records.size() - 1; i >= 0; i--) {
                if (records.get(i).isOpen()) {
                    return records.get(i);
                }
            }
        }
        return null;
    }

    /**
     * The last {@code maxLines} lines of the build's console output, without console notes, cut to
     * their last {@code maxChars} characters. Only the end of the log is read, a window of bytes
     * large enough to hold {@code maxChars} characters many times over. Run.getLog(int) would read
     * the log one byte, and two system calls, at a time and keep each line whole in memory, so one
     * long line, such as a progress bar redrawn with carriage returns, could keep the controller
     * busy for seconds and fill its heap to produce a few thousand characters.
     */
    static @NonNull String getConsoleLogTail(@NonNull Run<?, ?> run, int maxLines, int maxChars) {
        if (maxLines <= 0 || maxChars <= 0) {
            return "";
        }
        try {
            long length = run.getLogText().length();
            if (length <= 0) {
                return "";
            }
            int window = (int) Math.min(length, Math.max(MIN_LOG_TAIL_BYTES, 16L * maxChars));
            byte[] bytes;
            // Read as raw bytes. The log text's own readers stop a log that is still being written,
            // as it is in a post-build action, after 10,000 lines, short of its end.
            try (InputStream in = run.getLogInputStream()) {
                in.skipNBytes(length - window);
                bytes = in.readNBytes(window);
            }
            List<String> lines = new ArrayList<>();
            for (String line :
                    new String(bytes, run.getCharset()).replace("\r", "").split("\n", -1)) {
                lines.add(ConsoleNote.removeNotes(line));
            }
            if (lines.size() > 1 && lines.get(lines.size() - 1).isEmpty()) {
                lines.remove(lines.size() - 1); // after the newline that ends the log
            }
            // When the window begins part of the way through a line, that line is kept: its end is
            // the end of the real line, which is what a very long last line needs. Text before the
            // window could only matter if the window held fewer than maxChars characters.
            String joined = String.join("\n", lines.subList(Math.max(0, lines.size() - maxLines), lines.size()));
            if (joined.length() <= maxChars) {
                return joined;
            }
            String tail = joined.substring(joined.length() - maxChars);
            // A cut through a character outside the BMP would leave half of it, which is not text.
            return Character.isLowSurrogate(tail.charAt(0)) ? tail.substring(1) : tail;
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    static boolean isExecutorDisconnected(@NonNull Run<?, ?> run) {
        return hasDisconnectSignature(
                getConsoleLogTail(run, FAILURE_SIGNATURE_SCAN_LINES, FAILURE_SIGNATURE_SCAN_MAX_CHARS));
    }

    /** Whether console output contains one of the messages Jenkins logs when a build loses its agent. */
    static boolean hasDisconnectSignature(@NonNull String consoleTail) {
        String n = consoleTail.toLowerCase(Locale.ROOT);
        return n.contains("java.nio.channels.closedchannelexception")
                || (n.contains("backing channel") && n.contains("is disconnected"))
                || n.contains("jnlp4-connect connection")
                || n.contains("hudson.remoting.channelclosedexception")
                || n.contains("agent went offline")
                || n.contains("executor was removed")
                || n.contains("connection was broken");
    }
}
