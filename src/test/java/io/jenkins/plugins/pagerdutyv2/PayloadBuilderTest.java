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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.EnvVars;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class PayloadBuilderTest {

    @Test
    void dedupKeyIsStableAndHexSha256() {
        EnvVars env = new EnvVars();
        env.put("JOB_NAME", "my-job");
        env.put("BUILD_NUMBER", "42");

        String k1 = PayloadBuilder.dedupKey(env);
        String k2 = PayloadBuilder.dedupKey(env);

        assertEquals(k1, k2, "dedupKey should be stable for the same env");
        assertEquals(64, k1.length(), "SHA-256 hex should be 64 chars");
        assertTrue(k1.matches("^[0-9a-f]{64}$"), "dedupKey should be lowercase hex");
    }

    @Test
    void buildPayloadIncludesGitFieldsOnlyWhenPresent() {
        EnvVars env = new EnvVars();
        env.put("JOB_NAME", "job");
        env.put("BUILD_NUMBER", "1");
        env.put("JENKINS_URL", "http://jenkins/");

        Map<String, Object> payload = PayloadBuilder.buildPayload(env, "critical");
        assertEquals("critical", payload.get("severity"));

        @SuppressWarnings("unchecked")
        Map<String, Object> details = (Map<String, Object>) payload.get("custom_details");
        assertNotNull(details);
        assertFalse(details.containsKey("git_url"));
        assertFalse(details.containsKey("git_branch"));

        env.put("GIT_URL", "https://example/repo.git");
        env.put("GIT_BRANCH", "main");

        Map<String, Object> payload2 = PayloadBuilder.buildPayload(env, "error");
        @SuppressWarnings("unchecked")
        Map<String, Object> details2 = (Map<String, Object>) payload2.get("custom_details");
        assertEquals("https://example/repo.git", details2.get("git_url"));
        assertEquals("main", details2.get("git_branch"));
    }

    @Test
    void credentialsInTheRepositoryUrlAreNotSent() {
        EnvVars env = new EnvVars();
        env.put("GIT_URL", "https://ci-bot:glpat-secret@gitlab.example/org/app.git");

        @SuppressWarnings("unchecked")
        Map<String, Object> details =
                (Map<String, Object>) PayloadBuilder.buildPayload(env, "error").get("custom_details");

        assertEquals("https://gitlab.example/org/app.git", details.get("git_url"));
        assertEquals(
                "https://github.example/org/app.git",
                PayloadBuilder.withoutUserInfo("https://ghp_token@github.example/org/app.git"),
                "a token can stand where the user name goes");
        assertEquals("https://host/repo.git", PayloadBuilder.withoutUserInfo("https://user:p@ss@host/repo.git"));
        assertEquals("ssh://host:22/repo.git", PayloadBuilder.withoutUserInfo("ssh://git@host:22/repo.git"));
        assertEquals("git@github.com:org/app.git", PayloadBuilder.withoutUserInfo("git@github.com:org/app.git"));
        assertEquals("https://host/path@x", PayloadBuilder.withoutUserInfo("https://host/path@x"));
        assertEquals("https://host?a=b@c", PayloadBuilder.withoutUserInfo("https://host?a=b@c"));
    }

    @Test
    void aStoredPayloadLosesItsCredentialsBeforeItIsReplayed() {
        Map<String, Object> details = new LinkedHashMap<>(Map.of("git_url", "https://u:t@host/r.git"));
        Map<String, Object> payload = new LinkedHashMap<>(Map.of("custom_details", details));
        Map<String, Object> withoutDetails = new LinkedHashMap<>(Map.of("summary", "s"));

        PayloadBuilder.removeCredentials(payload);
        PayloadBuilder.removeCredentials(withoutDetails);

        assertEquals("https://host/r.git", details.get("git_url"));
        assertEquals(Map.of("summary", "s"), withoutDetails);
    }

    @Test
    void buildBodyHasExpectedShape() {
        Map<String, Object> payload = Map.of("summary", "x", "source", "y", "severity", "info");
        Map<String, Object> body = PayloadBuilder.buildBody("rk", "trigger", "dk", payload);

        assertEquals("rk", body.get("routing_key"));
        assertEquals("trigger", body.get("event_action"));
        assertEquals("dk", body.get("dedup_key"));
        assertSame(payload, body.get("payload"));
    }
}
