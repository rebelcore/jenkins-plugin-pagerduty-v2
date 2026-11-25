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

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.model.Run;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Builds PagerDuty Events API v2 request bodies.
 */
public final class PayloadBuilder {
    /**
     * The severities PagerDuty accepts, exactly as it spells them: it compares case-sensitively
     * and refuses a trigger with any other value. The order is the one the forms list them in.
     */
    static final List<String> SEVERITIES = List.of("critical", "error", "warning", "info");

    /** A URL's scheme, then everything up to an {@code @} before the host ends: its user part. */
    private static final Pattern USER_INFO = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*://)[^/?#]*@");

    private PayloadBuilder() {}

    /**
     * The dedup_key for {@code run}: a SHA-256 hex digest of {@code JOB_NAME#BUILD_NUMBER}, the
     * job's full name and the build's number, read from the build itself. The environment
     * variables of those names hold the same values, but a build can override them, with a build
     * parameter or with {@code withEnv}, and so send another job's dedup_key: its trigger would be
     * folded into that job's incident, and its resolve would close it.
     */
    public static @NonNull String dedupKey(@NonNull Run<?, ?> run) {
        return dedupKey(run.getParent().getFullName(), String.valueOf(run.getNumber()));
    }

    /**
     * Build a stable dedup_key as a SHA-256 hex digest of {@code JOB_NAME#BUILD_NUMBER}.
     * Stable for the lifetime of a single build; reproducible for tests. Events use {@link
     * #dedupKey(Run)}, which gives the same key from values a build cannot override.
     */
    public static @NonNull String dedupKey(@NonNull EnvVars env) {
        return dedupKey(env.get("JOB_NAME", "unknown-job"), env.get("BUILD_NUMBER", "0"));
    }

    private static @NonNull String dedupKey(@NonNull String job, @NonNull String build) {
        String raw = job + "#" + build;

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return raw;
        }
    }

    public static @NonNull Map<String, Object> buildPayload(@NonNull EnvVars env, @NonNull String severity) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", "Jenkins " + env.get("JOB_NAME", "job") + " build " + env.get("BUILD_NUMBER", "?"));
        payload.put("source", env.get("JENKINS_URL", "jenkins"));
        payload.put("severity", severity);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("job_name", env.get("JOB_NAME"));
        details.put("build_number", env.get("BUILD_NUMBER"));
        details.put("build_url", env.get("BUILD_URL"));
        details.put("node_name", env.get("NODE_NAME"));
        String gitUrl = env.get("GIT_URL");
        if (gitUrl != null && !gitUrl.trim().isEmpty()) {
            details.put("git_url", withoutUserInfo(gitUrl));
        }
        String gitBranch = env.get("GIT_BRANCH");
        if (gitBranch != null && !gitBranch.trim().isEmpty()) {
            details.put("git_branch", gitBranch);
        }
        payload.put("custom_details", details);
        return payload;
    }

    /**
     * {@code url} without the user name and password a repository URL can carry, as in {@code
     * https://user:token@host/repo.git}. The Git plugin sets GIT_URL to the URL exactly as it is
     * configured, and the payload goes to PagerDuty and everyone it notifies. A token can stand
     * where the user name goes, so the whole user part is dropped.
     */
    static @NonNull String withoutUserInfo(@NonNull String url) {
        return USER_INFO.matcher(url).replaceFirst("$1");
    }

    /**
     * Drops the credentials from the {@code git_url} of a payload stored by an earlier version,
     * before it is replayed in a resolve.
     */
    static void removeCredentials(@NonNull Map<String, Object> payload) {
        if (payload.get("custom_details") instanceof Map<?, ?> details
                && details.get("git_url") instanceof String url) {
            @SuppressWarnings("unchecked")
            Map<String, Object> writable = (Map<String, Object>) details;
            writable.put("git_url", withoutUserInfo(url));
        }
    }

    public static @NonNull Map<String, Object> buildBody(
            @NonNull String routingKey,
            @NonNull String action,
            @NonNull String dedupKey,
            @NonNull Map<String, Object> payload) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("routing_key", routingKey);
        body.put("event_action", action);
        body.put("dedup_key", dedupKey);
        body.put("payload", payload);
        return body;
    }
}
