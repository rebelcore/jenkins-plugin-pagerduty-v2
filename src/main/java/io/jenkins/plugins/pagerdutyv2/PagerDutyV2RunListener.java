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
import hudson.EnvVars;
import hudson.Extension;
import hudson.model.AbstractProject;
import hudson.model.Build;
import hudson.model.Job;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.tasks.Publisher;
import hudson.util.DescribableList;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Controller-side fallback that fires PagerDuty events for builds whose
 * post-build action never ran. {@link PagerDutyV2Notifier} does not need a
 * workspace, so it normally sends the event itself even when the agent
 * disconnected mid-build; this covers any build that still ends without it.
 *
 * <p>{@link RunListener#onFinalized} runs on the controller after the build's
 * final state is recorded, regardless of agent state, and does not require a
 * {@code FilePath} or {@code Launcher}. If the publisher already handled the
 * event, it stamps {@link PagerDutyV2HandledAction} on the run and we
 * short-circuit here.</p>
 *
 * <p>Pipeline jobs are not handled here: their {@code pagerDutyV2} step is
 * intentionally opt-in inside the user's script. Pipeline authors who need
 * disconnect-resilient alerting should wrap their build in
 * {@code catchError} / {@code post { failure { ... } }}.</p>
 */
@Extension
public final class PagerDutyV2RunListener extends RunListener<Run<?, ?>> {

    private static final Logger LOGGER = Logger.getLogger(PagerDutyV2RunListener.class.getName());

    @Override
    public void onFinalized(@NonNull Run<?, ?> run) {
        // Only builds that run their own post-build actions: freestyle builds and matrix
        // configurations. A matrix parent build runs none, and its configurations have already sent
        // their events, so treating it as a skipped build would page once more for the whole matrix.
        if (!(run instanceof Build)) {
            return;
        }
        if (run.getAction(PagerDutyV2HandledAction.class) != null) {
            return; // PagerDutyV2Notifier#perform already handled (or deliberately skipped) this build
        }

        PagerDutyV2Notifier notifier = findNotifier(run.getParent());
        if (notifier == null) {
            return; // job has no PagerDuty post-build action; nothing to do
        }

        // The build's console is closed by now, so what the dispatcher would have written there goes
        // to the system log. It is collected first and logged as one record naming the build:
        // logged line by line, its messages would not say which build they are about.
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        TaskListener listener = new StreamTaskListener(output, StandardCharsets.UTF_8);
        try {
            EnvVars env = run.getEnvironment(listener);
            PagerDutyV2Dispatcher.dispatch(run, env, new PagerDutyV2Dispatcher.Config(notifier), listener);
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING, "[pagerduty-v2] Listener-side dispatch failed for " + run.getFullDisplayName(), e);
        } finally {
            String text = output.toString(StandardCharsets.UTF_8).strip();
            if (!text.isEmpty()) {
                LOGGER.log(
                        Level.INFO,
                        "[pagerduty-v2] {0}: its post-build action did not run, so the controller handled it:\n{1}",
                        new Object[] {run.getFullDisplayName(), text});
            }
        }
    }

    private static @CheckForNull PagerDutyV2Notifier findNotifier(@NonNull Job<?, ?> job) {
        if (!(job instanceof AbstractProject)) {
            return null; // freestyle / matrix only; skip pipeline jobs (which use the step)
        }
        AbstractProject<?, ?> ap = (AbstractProject<?, ?>) job;
        DescribableList<Publisher, hudson.model.Descriptor<Publisher>> publishers = ap.getPublishersList();
        for (Publisher p : publishers) {
            if (p instanceof PagerDutyV2Notifier) {
                return (PagerDutyV2Notifier) p;
            }
        }
        return null;
    }
}
