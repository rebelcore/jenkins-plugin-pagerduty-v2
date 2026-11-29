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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * An endpoint that answers with a redirect. Following a 307 or 308 would send the routing key on
 * to wherever it points, and following a 301 or 302 would turn the event into a GET whose answer
 * would count as delivered, so a redirect fails the send instead.
 */
@WithJenkins
class EndpointRedirectTest {

    @Test
    void aRedirectFailsTheSendAndNothingReachesItsTarget(JenkinsRule j) throws Exception {
        for (int status : new int[] {307, 302}) {
            try (FakeEventsApi target = new FakeEventsApi()) {
                target.configurePlugin("rk_test");
                HttpServer endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                endpoint.createContext("/v2/enqueue", exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    exchange.getResponseHeaders().add("Location", target.url());
                    exchange.sendResponseHeaders(status, -1);
                    exchange.close();
                });
                endpoint.start();
                try {
                    PagerDutyV2GlobalConfiguration.get()
                            .setEndpointUrl(
                                    "http://127.0.0.1:" + endpoint.getAddress().getPort() + "/v2/enqueue");
                    FreeStyleProject p = j.createFreeStyleProject();
                    p.getBuildersList().add(new FailureBuilder());
                    PagerDutyV2Notifier n = new PagerDutyV2Notifier();
                    n.setService("svc");
                    p.getPublishersList().add(n);

                    FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);

                    j.assertLogContains("PagerDuty enqueue failed: HTTP " + status, b);
                    assertEquals(0, target.events().size(), "HTTP " + status + " sent the event on");
                    assertNull(b.getAction(PagerDutyV2RunAction.class), "nothing was delivered, so nothing is open");
                } finally {
                    endpoint.stop(0);
                }
            }
        }
    }
}
