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

import hudson.Launcher;
import hudson.matrix.AxisList;
import hudson.matrix.Combination;
import hudson.matrix.MatrixBuild;
import hudson.matrix.MatrixConfiguration;
import hudson.matrix.MatrixProject;
import hudson.matrix.MatrixRun;
import hudson.matrix.TextAxis;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.Result;
import hudson.tasks.Builder;
import hudson.tasks.LogRotator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import jenkins.model.GlobalBuildDiscarderListener;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * In a matrix job the post-build action runs in every configuration. The parent build runs no
 * publishers of its own, so it must not look to the disconnect fallback like one that was skipped.
 */
@WithJenkins
class MatrixProjectTest {

    @Test
    void onlyTheFailingConfigurationSendsAnEvent(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            MatrixProject p = j.createProject(MatrixProject.class, "mx");
            p.setAxes(new AxisList(new TextAxis("axis", "a", "b")));
            p.getBuildersList().add(new FailWhenAxisIs("a"));
            PagerDutyV2Notifier n = new PagerDutyV2Notifier();
            n.setService("svc");
            n.setTriggerOnFailure(true);
            p.getPublishersList().add(n);

            j.buildAndAssertStatus(Result.FAILURE, p);
            j.waitUntilNoActivity();

            assertEquals(1, api.events().size(), "one event, from the axis=a configuration");
        }
    }

    @Test
    void theRunThatOpenedAnIncidentSurvivesBuildRetention(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FailingAxes failing = new FailingAxes();
            MatrixProject p = j.createProject(MatrixProject.class, "mx-retention");
            p.setAxes(new AxisList(new TextAxis("axis", "a", "b")));
            // Keep only the newest build: deleting a matrix build deletes its configurations' runs.
            p.setBuildDiscarder(new LogRotator(-1, 1, -1, -1));
            p.getBuildersList().add(failing);
            PagerDutyV2Notifier n = new PagerDutyV2Notifier();
            n.setService("svc");
            p.getPublishersList().add(n);

            failing.axes.addAll(List.of("a", "b"));
            MatrixBuild first = build(j, p, Result.FAILURE);
            build(j, p, Result.FAILURE);
            failing.axes.remove("a");
            build(j, p, Result.FAILURE);

            assertTrue(first.isKeepLog(), "axis=b's incident is still open, though axis=a's is resolved");
            assertNotNull(runOf(p, "a", 1), "the run holding axis=a's incident outlived build retention");
            assertNotNull(runOf(p, "b", 1));

            failing.axes.clear();
            build(j, p, Result.SUCCESS);

            List<Map<String, Object>> events = api.events();
            assertEquals(4, events.size(), "a trigger and a resolve for each configuration");
            assertEquals(
                    2,
                    events.stream()
                            .filter(e -> "resolve".equals(e.get("event_action")))
                            .count());
            assertFalse(first.isKeepLog(), "released once the last of its incidents is resolved");
        }
    }

    private static MatrixBuild build(JenkinsRule j, MatrixProject p, Result result) throws Exception {
        MatrixBuild b = j.buildAndAssertStatus(result, p);
        j.waitUntilNoActivity();
        // Build retention runs in the background once a build is finalized.
        GlobalBuildDiscarderListener.await();
        return b;
    }

    private static MatrixRun runOf(MatrixProject p, String axis, int number) {
        MatrixConfiguration c = p.getItem(Combination.fromString("axis=" + axis));
        return c == null ? null : c.getBuildByNumber(number);
    }

    /**
     * Fails the configurations whose {@code axis} value is in {@link #axes}, and passes the rest.
     * The set is changed between builds, so it is not saved with the job.
     */
    static final class FailingAxes extends Builder {
        final transient Set<String> axes = ConcurrentHashMap.newKeySet();

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            return !axes.contains(build.getBuildVariables().get("axis"));
        }
    }

    /** Fails the configurations whose {@code axis} value is {@code failing}, and passes the rest. */
    static final class FailWhenAxisIs extends Builder {
        private final String failing;

        FailWhenAxisIs(String failing) {
            this.failing = failing;
        }

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            return !failing.equals(build.getBuildVariables().get("axis"));
        }
    }
}
