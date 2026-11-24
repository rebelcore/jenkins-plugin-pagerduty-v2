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
import io.jenkins.plugins.okhttp.api.JenkinsOkHttpClient;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * HTTP client for PagerDuty Events API v2.
 *
 * Retries on 429 and 5xx with exponential backoff + jitter.
 * Reuses a process-wide OkHttp client (connection pool, dispatcher).
 * Follows the Jenkins proxy configuration, looked up again for every request.
 */
public final class PagerDutyV2Client {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** Max attempts including the initial try. */
    static final int MAX_ATTEMPTS = 4;
    /** Base backoff in millis; doubles each attempt; jittered ±25%. */
    static final long BASE_BACKOFF_MS = 500L;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static volatile OkHttpClient shared;

    private final OkHttpClient http;
    private final String endpointUrl;

    public PagerDutyV2Client(@NonNull String endpointUrl) {
        this(endpointUrl, sharedClient());
    }

    /** Test seam: inject a custom client (e.g. zero-backoff for fast tests). */
    PagerDutyV2Client(@NonNull String endpointUrl, @NonNull OkHttpClient http) {
        this.endpointUrl = endpointUrl;
        this.http = http;
    }

    private static OkHttpClient sharedClient() {
        OkHttpClient c = shared;
        if (c != null) {
            return c;
        }
        synchronized (PagerDutyV2Client.class) {
            if (shared == null) {
                // okhttp-api's builder asks Jenkins for the proxy on every request, for the host that
                // request goes to, and answers proxy authentication with the configured credentials.
                // Choosing one proxy up front, as before, ignored credentials, the no-proxy list for
                // a custom endpoint, and any proxy change made after the first event.
                //
                // Redirects are not followed. OkHttp would send the same POST, routing key and all,
                // on to wherever a 307 or 308 points, another host or plain http included, and
                // would turn a 301 or 302 into a GET whose 200 would count as a delivered event.
                // A redirect now fails like any other answer that is not a 2xx.
                shared = JenkinsOkHttpClient.newClientBuilder(new OkHttpClient())
                        .callTimeout(Duration.ofSeconds(15))
                        .connectTimeout(Duration.ofSeconds(10))
                        .readTimeout(Duration.ofSeconds(15))
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
            }
            return shared;
        }
    }

    public void postEvent(@NonNull Map<String, Object> body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);

        IOException lastIo = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Request req = new Request.Builder()
                    .url(endpointUrl)
                    .post(RequestBody.create(bytes, JSON))
                    .build();

            int code = -1;
            String snippet = "";
            try (Response resp = http.newCall(req).execute()) {
                if (resp.isSuccessful()) {
                    return;
                }
                code = resp.code();
                snippet = bodySnippet(resp);
            } catch (IOException io) {
                lastIo = io;
                // An interrupt, such as the build being aborted, ends the retries too.
                if (attempt == MAX_ATTEMPTS || Thread.currentThread().isInterrupted()) {
                    throw io;
                }
                sleepBackoff(attempt);
                continue;
            }

            // HTTP error response: decide retry or surface the failure.
            if (!isRetryable(code) || attempt == MAX_ATTEMPTS) {
                throw new IOException("PagerDuty enqueue failed: HTTP " + code + " " + snippet);
            }
            sleepBackoff(attempt);
        }
        if (lastIo != null) {
            throw lastIo;
        }
    }

    private static boolean isRetryable(int code) {
        return code == 429 || (code >= 500 && code < 600);
    }

    private static String bodySnippet(Response resp) {
        try {
            String s = resp.body().string();
            return s.length() > 500 ? s.substring(0, 500) + "..." : s;
        } catch (IOException e) {
            return "";
        }
    }

    /** Waits before the next attempt. Being interrupted while waiting ends the retries. */
    private static void sleepBackoff(int attempt) throws InterruptedIOException {
        long base = BASE_BACKOFF_MS * (1L << (attempt - 1));
        long jitter = (long) (base * 0.25);
        long delta = jitter == 0 ? 0 : ThreadLocalRandom.current().nextLong(-jitter, jitter + 1);
        long sleep = Math.max(0L, base + delta);
        if (sleep == 0L) {
            return;
        }
        try {
            Thread.sleep(sleep);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            InterruptedIOException stop =
                    new InterruptedIOException("Interrupted while waiting to retry the PagerDuty event");
            stop.initCause(ie);
            throw stop;
        }
    }
}
