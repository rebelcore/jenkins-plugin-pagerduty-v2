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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.UnstableBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Builds for which the post-build action deliberately sends nothing. Each still records why, so the
 * disconnect fallback knows the build was dealt with and does not send the event instead.
 */
@WithJenkins
class SkippedEventsTest {

    @Test
    void aDisabledPluginSendsNothing(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            PagerDutyV2GlobalConfiguration.get().setDisabled(true);

            FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, failingProject(j, "svc"));

            assertEquals(0, api.events().size());
            j.assertLogContains("PagerDuty is disabled in system configuration; skipping.", b);
            assertEquals("disabled", reason(b));
        }
    }

    @Test
    void aJobWithoutAServiceSendsNothing(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");

            FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, failingProject(j, ""));

            assertEquals(0, api.events().size());
            j.assertLogContains("Service is required; skipping PagerDuty notification.", b);
            assertEquals("no-service", reason(b));
        }
    }

    @Test
    void nothingIsSentWithoutARoutingKey(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            PagerDutyV2GlobalConfiguration.get().setEndpointUrl(api.url());

            FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, failingProject(j, "svc"));

            assertEquals(0, api.events().size());
            j.assertLogContains("No routing key credential configured; skipping.", b);
            assertEquals("no-routing-key", reason(b));
        }
    }

    @Test
    void aSecondFailureDoesNotOpenASecondIncident(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");

            j.buildAndAssertStatus(Result.FAILURE, p);
            FreeStyleBuild second = j.buildAndAssertStatus(Result.FAILURE, p);

            assertEquals(1, api.events().size());
            j.assertLogContains("Open incident already exists", second);
            assertEquals("open-incident-exists", reason(second));
        }
    }

    @Test
    void aGreenBuildWithNothingOpenSendsNothing(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");
            p.getBuildersList().clear();

            FreeStyleBuild b = j.buildAndAssertSuccess(p);

            assertEquals(0, api.events().size());
            assertEquals("no-action", reason(b));
        }
    }

    @Test
    void anIncidentIsLeftToPagerDutyWhenResolvingIsTurnedOff(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");
            p.getPublishersList().get(PagerDutyV2Notifier.class).setResolveOnBackToNormal(false);

            FreeStyleBuild failed = j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            FreeStyleBuild green = j.buildAndAssertSuccess(p);
            p.getBuildersList().add(new FailureBuilder());
            FreeStyleBuild failedAgain = j.buildAndAssertStatus(Result.FAILURE, p);

            List<Map<String, Object>> events = api.events();
            assertEquals(List.of("trigger", "trigger"), actions(events), "no resolve, and the next failure pages");
            assertNotEquals(events.get(0).get("dedup_key"), events.get(1).get("dedup_key"));
            assertEquals("left-to-pagerduty", reason(green));
            j.assertLogContains("leaving the incident", green);
            assertFalse(failed.getAction(PagerDutyV2RunAction.class).isOpen(), "no longer tracked");
            assertFalse(failed.isKeepLog(), "released to build retention");
            assertEquals("trigger", reason(failedAgain));
        }
    }

    @Test
    void aJobThatDoesNotResolveKeepsItsIncidentUntilItIsGreenAgain(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");
            p.getPublishersList().get(PagerDutyV2Notifier.class).setResolveOnBackToNormal(false);

            j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            p.getBuildersList().add(new UnstableBuilder());
            FreeStyleBuild unstable = j.buildAndAssertStatus(Result.UNSTABLE, p);
            p.getBuildersList().clear();
            p.getBuildersList().add(new FailureBuilder());
            FreeStyleBuild failedAgain = j.buildAndAssertStatus(Result.FAILURE, p);

            assertEquals(1, api.events().size(), "an UNSTABLE build between two failures is not a recovery");
            assertEquals("no-action", reason(unstable));
            assertEquals("open-incident-exists", reason(failedAgain));
        }
    }

    @Test
    void aJobThatAlertsOnSuccessAlertsAgainOnceABuildDidNotSucceed(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");
            PagerDutyV2Notifier n = p.getPublishersList().get(PagerDutyV2Notifier.class);
            n.setTriggerOnSuccess(true);
            n.setTriggerOnFailure(false);
            p.getBuildersList().clear();

            FreeStyleBuild first = j.buildAndAssertSuccess(p);
            FreeStyleBuild second = j.buildAndAssertSuccess(p);
            p.getBuildersList().add(new FailureBuilder());
            FreeStyleBuild failed = j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            j.buildAndAssertSuccess(p);

            assertEquals(List.of("trigger", "trigger"), actions(api.events()));
            assertEquals("open-incident-exists", reason(second), "one incident for one run of green builds");
            assertEquals("left-to-pagerduty", reason(failed));
            assertFalse(first.isKeepLog());
        }
    }

    @Test
    void aResolvingJobKeepsItsIncidentThroughABuildThatNeitherTriggersNorResolves(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            FreeStyleProject p = failingProject(j, "svc");

            j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            p.getBuildersList().add(new UnstableBuilder());
            FreeStyleBuild unstable = j.buildAndAssertStatus(Result.UNSTABLE, p);
            p.getBuildersList().clear();
            p.getBuildersList().add(new FailureBuilder());
            FreeStyleBuild failedAgain = j.buildAndAssertStatus(Result.FAILURE, p);
            p.getBuildersList().clear();
            j.buildAndAssertSuccess(p);

            List<Map<String, Object>> events = api.events();
            assertEquals(List.of("trigger", "resolve"), actions(events), "one incident, resolved once green");
            assertEquals(events.get(0).get("dedup_key"), events.get(1).get("dedup_key"));
            assertEquals("no-action", reason(unstable));
            assertEquals("open-incident-exists", reason(failedAgain));
        }
    }

    private static List<Object> actions(List<Map<String, Object>> events) {
        return events.stream().map(e -> e.get("event_action")).toList();
    }

    private static FreeStyleProject failingProject(JenkinsRule j, String service) throws IOException {
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(new FailureBuilder());
        PagerDutyV2Notifier n = new PagerDutyV2Notifier();
        n.setService(service);
        p.getPublishersList().add(n);
        return p;
    }

    private static String reason(FreeStyleBuild b) {
        return b.getAction(PagerDutyV2HandledAction.class).getReason();
    }
}
