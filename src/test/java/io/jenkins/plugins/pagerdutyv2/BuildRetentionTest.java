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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Job;
import hudson.model.Result;
import hudson.tasks.BuildTrigger;
import hudson.tasks.Builder;
import hudson.tasks.Fingerprinter;
import hudson.tasks.LogRotator;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import jenkins.model.GlobalBuildDiscarderListener;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * An open incident is recorded on the build that triggered it. If build retention deleted that
 * build, the incident could never be resolved and the next failure would open a second one.
 */
@WithJenkins
class BuildRetentionTest {

    @Test
    void theBuildThatOpenedAnIncidentIsKeptUntilItIsResolved(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = j.createFreeStyleProject();
            // Keep only the newest build.
            p.setBuildDiscarder(new LogRotator(-1, 1, -1, -1));
            p.getBuildersList().add(new FailureBuilder());
            PagerDutyV2Notifier n = new PagerDutyV2Notifier();
            n.setService("svc");
            n.setTriggerOnFailure(true);
            n.setResolveOnBackToNormal(true);
            p.getPublishersList().add(n);

            FreeStyleBuild first = j.buildAndAssertStatus(Result.FAILURE, p);
            j.buildAndAssertStatus(Result.FAILURE, p);
            j.buildAndAssertStatus(Result.FAILURE, p);
            // Build retention runs in the background once a build is finalized; without waiting,
            // the build would still be there whether or not it was kept.
            j.waitUntilNoActivity();
            GlobalBuildDiscarderListener.await();

            assertEquals(1, api.events().size(), "one incident, however many failures follow");
            assertNotNull(p.getBuildByNumber(first.getNumber()), "the build holding the open incident is kept");
            assertTrue(first.isKeepLog());

            p.getBuildersList().clear();
            j.buildAndAssertSuccess(p);

            List<Map<String, Object>> events = api.events();
            assertEquals(2, events.size());
            assertEquals("resolve", events.get(1).get("event_action"));
            assertEquals(events.get(0).get("dedup_key"), events.get(1).get("dedup_key"));
            assertFalse(first.isKeepLog(), "once resolved, build retention applies to it again");
        }
    }

    @Test
    void aBuildSomeoneAlreadyKeepsStaysKeptAfterTheResolve(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = j.createFreeStyleProject();
            // Build steps stop at the first failure, so the keep has to come first.
            p.getBuildersList().add(new KeepForeverBuilder());
            p.getBuildersList().add(new FailureBuilder());
            PagerDutyV2Notifier n = new PagerDutyV2Notifier();
            n.setService("svc");
            n.setTriggerOnFailure(true);
            n.setResolveOnBackToNormal(true);
            p.getPublishersList().add(n);

            FreeStyleBuild first = j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            j.buildAndAssertSuccess(p);

            assertEquals(2, api.events().size());
            assertTrue(first.isKeepLog(), "the plugin must not undo a keep it did not set");
        }
    }

    @Test
    void aBuildHeldOnlyForADownstreamJobGetsItsOwnMark(JenkinsRule j) throws Exception {
        FreeStyleProject up = j.createFreeStyleProject("up");
        FreeStyleProject down = j.createFreeStyleProject("down");
        for (FreeStyleProject p : List.of(up, down)) {
            p.getBuildersList().add(new WriteArtifact());
            p.getPublishersList().add(new Fingerprinter("artifact.txt"));
        }
        up.getPublishersList().add(new BuildTrigger("down", Result.SUCCESS));
        // "Keep the builds of its dependencies" has no public setter.
        Field keepDependencies = Job.class.getDeclaredField("keepDependencies");
        keepDependencies.setAccessible(true);
        keepDependencies.setBoolean(down, true);
        j.jenkins.rebuildDependencyGraph();
        FreeStyleBuild upstream = j.buildAndAssertSuccess(up);
        j.waitUntilNoActivity();
        FreeStyleBuild downstream = down.getBuildByNumber(1);
        assertTrue(upstream.isKeepLog() && !upstream.canToggleLogKeep(), "precondition: held only for down #1");

        PagerDutyV2RunAction open = new PagerDutyV2RunAction("dedup", "{}");
        upstream.addAction(open);
        open.keepOwnerWhileOpen();
        downstream.delete(); // what down's own build retention does in time

        assertTrue(upstream.isKeepLog(), "the build holding an open incident is still kept");
        open.stopKeepingOwner();
        assertFalse(upstream.isKeepLog(), "and released once the incident is closed");
    }

    /** Writes the same bytes to artifact.txt in every job, so that both jobs fingerprint one file. */
    static final class WriteArtifact extends TestBuilder {
        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                throws IOException, InterruptedException {
            FilePath workspace = build.getWorkspace();
            if (workspace == null) {
                throw new IOException("no workspace");
            }
            workspace.child("artifact.txt").write("the same bytes in both jobs", "UTF-8");
            return true;
        }
    }

    /** Marks its build "keep forever", as a user would, before the post-build action runs. */
    static final class KeepForeverBuilder extends Builder {
        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                throws IOException {
            build.keepLog(true);
            return true;
        }
    }
}
