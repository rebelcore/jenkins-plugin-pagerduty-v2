# Changelog

Entries use the Prometheus format. Each release heading is `## <version> / <date>`
and must match the VERSION file when develop is merged into master.

Each entry is one line, starting with one of these tags:
- `[CHANGE]` is anything a user must act on (breaking).
- `[FEATURE]` is new capability.
- `[ENHANCEMENT]` improves existing capability.
- `[BUGFIX]` fixes a bug.

Only write changes a user will notice. Internal changes appear in the generated
release notes from pull request labels, not here.

## main / unreleased

* [CHANGE] Security: redirects from the Events API endpoint are no longer followed, and the send fails instead. A 307 or 308 used to send the event, routing key included, on to wherever it pointed, and a 301 or 302 turned it into a GET that counted as delivered. If your endpoint redirects, set it to the URL it redirects to.
* [ENHANCEMENT] The console log tail and the agent disconnect check read only the end of the log. A long last line, such as a progress bar, used to take seconds of controller time per incident.
* [ENHANCEMENT] A failing build counts earlier failures only up to "Consecutive builds before trigger", and a build that does not trigger looks back through the job's earlier builds only when it may resolve an incident or leave one to PagerDuty.
* [ENHANCEMENT] The disconnect fallback names the build in the system log, so its messages can be told apart.
* [BUGFIX] Security: the `dedup_key` is read from the build itself. A build that set `JOB_NAME` or `BUILD_NUMBER`, through a build parameter, `withEnv` or `env`, used to send another job's key, so any job could resolve another job's incident and stop it from paging again.
* [BUGFIX] Security: a user name, password or token in a Git repository URL is no longer sent to PagerDuty in `custom_details.git_url`, including in the resolve of an incident opened before this release.
* [BUGFIX] Security: the list of services is no longer shown outside a job to users who are not administrators.
* [BUGFIX] A job with "Resolve when back to normal" off, or one that triggers on `SUCCESS`, pages again once it has recovered, and leaves the earlier incident to be resolved in PagerDuty. It used to page once in its lifetime and keep that build forever.
* [BUGFIX] Builds of one job that finish at the same time take turns with PagerDuty, so a Pipeline running concurrent builds opens one incident for one outage, not one per build, and a failure is no longer missed while another build's resolve is being sent.
* [BUGFIX] A Pipeline that triggers, resolves and triggers again in one build can resolve that second incident. No later resolve could find it.
* [BUGFIX] In a matrix job, a configuration's build with an open incident is kept until the incident is resolved. Build retention used to delete it along with its matrix build, and the next failure opened a second incident.
* [BUGFIX] An incident opened before 1.2.0 by a job in sandbox mode is resolved with the sandbox key. Its resolve used to go to the primary integration, which dropped it while the build said it was resolved.
* [BUGFIX] The build that opened an incident before 1.2.0 is kept until the incident is resolved, as builds that opened one since are. Build retention could delete it, and the next failure opened a second incident.
* [BUGFIX] A build that opened an incident and was kept only for a downstream job that keeps its dependencies is kept in its own right, so it is not deleted once the downstream build is.
* [BUGFIX] Saving a job in sandbox mode while no sandbox key is configured keeps sandbox mode on. It used to turn it off without a word, so the job paged the primary integration once the sandbox key was back.
* [BUGFIX] A setting left out of a job's `config.xml` takes its default. A job written by hand or by a tool with only its service used to load with alerting on failure and resolving both off.
* [BUGFIX] A job whose `config.xml` was written without a severity, by hand or by a tool, now triggers at `error`. It used to send no severity, which PagerDuty rejects.
* [BUGFIX] A severity set from Job DSL, JCasC, a Pipeline or `config.xml` is lower-cased, so `Critical` triggers at `critical`, and one PagerDuty does not accept triggers at `error`. PagerDuty refused such a trigger, so the job never opened an incident.
* [BUGFIX] The Pipeline Syntax page lists the `pagerDutyV2` step's actions and severities in a fixed order, starting with its defaults, `trigger` and `critical`. Every restart of Jenkins used to reorder them, so a new step could start on `resolve` or on any severity.
* [BUGFIX] The `pagerDutyV2` step rejects an unknown action or severity even while PagerDuty is disabled or has no routing key, and resolves an incident opened with the sandbox key when no primary key is configured.
* [BUGFIX] `pagerDutyV2Notifier` called from a Pipeline before the build has a result says so in the build log. It used to do nothing without a word.

## 1.2.0 / 2026-09-24

* [CHANGE] Requires Jenkins 2.568.1 or newer (was 2.541.1).
* [CHANGE] Releases attach `pagerduty-v2-<version>.hpi`, the same file as `pagerduty-v2.hpi`, and `sha256sums.txt`. The `.jpi` copy and `checksums.sha256` are no longer published.
* [BUGFIX] Security: builds that triggered an event under 1.0.0 still held the routing key in their `build.xml`. Each such build is now rewritten without it the first time it loads. If you ran 1.0.0, rotate the integration key if copies of `JENKINS_HOME`, such as backups, may have been exposed.
* [BUGFIX] A freestyle build whose agent disconnected before its post-build actions no longer fails with "no workspace": the post-build action runs without one and sends the event itself, and a green build stays green.
* [BUGFIX] When sending an event fails, the disconnect fallback no longer sends it again, which doubled the retries and could leave a green build red without its resolve.
* [BUGFIX] The build that opened an incident is kept until the incident is resolved. Build retention could delete it first, leaving the incident open forever and letting the next failure open a second one.
* [BUGFIX] Matrix jobs no longer send an extra event for the parent build on top of the events from their configurations.
* [BUGFIX] The `pagerDutyV2` pipeline step no longer triggers a second incident while one is already open for the job.
* [BUGFIX] Events follow the Jenkins proxy configuration on every request: proxy credentials and the no-proxy list now apply, and a proxy change takes effect without a restart.
* [BUGFIX] A resolve uses the routing key its trigger used, primary or sandbox, instead of the job's current sandbox setting, which could send it to an integration that silently dropped it. If that key is no longer configured, the incident stays open and the build log says why.
* [BUGFIX] A 1.0.0 build record whose stored payload is not a JSON object no longer makes every resolve of its incident fail; the payload is read as empty, as other unreadable records already were.

## 1.1.0 / 2026-04-28

* [FEATURE] Freestyle jobs still alert when the agent disconnects mid-build: a controller-side listener sends the event when the post-build action could not run, and a build never sends two.
* [FEATURE] Retry transient HTTP errors (429 and 5xx) with exponential backoff and jitter, up to 4 attempts.
* [FEATURE] Honour the Jenkins proxy configuration when posting to PagerDuty.
* [ENHANCEMENT] Validate the Events API endpoint URL in the system configuration: `http(s)://` and a host are required, and plain HTTP shows a warning.
* [ENHANCEMENT] Validate the pipeline step's `action` and `severity`, with dropdowns in the step configuration.
* [ENHANCEMENT] Credential dropdowns list only matching credentials, keep the current value, require POST, and show non-administrators the current value only.
* [ENHANCEMENT] Share one HTTP client across all events instead of creating one per event.
* [ENHANCEMENT] Saving the system configuration writes the plugin's settings once instead of once per field.
* [BUGFIX] Security: the routing key is no longer written to `build.xml`. Only the event payload is stored, and the key is read from the credential each time an event is sent. Builds recorded by 1.0.0 still load, and rotating the key no longer breaks resolving older incidents.

## 1.0.0 / 2026-01-27

* [FEATURE] Initial release.
