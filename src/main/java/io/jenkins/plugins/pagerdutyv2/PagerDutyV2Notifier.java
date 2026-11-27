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
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.BuildStepMonitor;
import hudson.tasks.Notifier;
import hudson.tasks.Publisher;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import jenkins.model.Jenkins;
import jenkins.tasks.SimpleBuildStep;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Freestyle/classic post-build notifier that:
 *  - sends TRIGGER on failure-ish
 *  - sends RESOLVE on success after a previous trigger
 *  - reuses trigger payload on resolve by replaying stored JSON
 */
public final class PagerDutyV2Notifier extends Notifier implements SimpleBuildStep {

    private String severityOnFailure = "error";

    // Job-level options
    private String service = "";
    private String tags = "";

    /** If true, use the sandbox routing key configured in global settings (when defined). */
    private boolean sandboxMode = false;

    // The settings whose default is not Java's own are boxed. XStream does not run field
    // initialisers, so a config.xml written by hand or by a tool without one of these elements
    // would otherwise load it as false or 0: a job that never alerts on failure, never resolves,
    // or sends an empty log tail. A missing element loads as null, and the getter supplies the
    // default instead. The element names, and so every saved job, stay the same.
    private Integer consecutiveBuildsBeforeTrigger = 1;
    private boolean triggerOnSuccess = false;
    private Boolean triggerOnFailure = true;
    private boolean triggerOnUnstable = false;
    private boolean triggerOnAbort = false;
    private boolean triggerOnNotBuilt = false;
    private Boolean resolveOnBackToNormal = true;

    // Optional: include a tail of the console log in trigger events
    private boolean includeConsoleLogTail = false;
    private Integer consoleLogTailLines = 200;

    // Optional: override the PagerDuty event summary
    private boolean useCustomSummary = false;
    private String customSummary = "";

    @DataBoundConstructor
    public PagerDutyV2Notifier() {}

    public @NonNull String getSeverityOnFailure() {
        // PagerDuty refuses a trigger without one of its four severities, spelled exactly as it
        // spells them. XStream does not run field initialisers, so a config.xml written by hand or
        // by a tool without this element loads it as null, and Job DSL, JCasC and a Pipeline can
        // set any text at all. Anything that is not one of the four triggers at error instead of
        // never opening an incident.
        String s = severityOnFailure == null ? "" : severityOnFailure.trim().toLowerCase(Locale.ROOT);
        return PayloadBuilder.SEVERITIES.contains(s) ? s : "error";
    }

    @DataBoundSetter
    public void setSeverityOnFailure(String severityOnFailure) {
        if (severityOnFailure != null && !severityOnFailure.isBlank()) {
            this.severityOnFailure = severityOnFailure.trim().toLowerCase(Locale.ROOT);
        }
    }

    public @NonNull String getService() {
        return service == null ? "" : service;
    }

    @DataBoundSetter
    public void setService(String service) {
        this.service = service != null ? service.trim() : "";
    }

    public @NonNull String getTags() {
        return tags == null ? "" : tags;
    }

    public boolean isSandboxMode() {
        return sandboxMode;
    }

    @DataBoundSetter
    public void setSandboxMode(boolean sandboxMode) {
        this.sandboxMode = sandboxMode;
    }

    @DataBoundSetter
    public void setTags(String tags) {
        this.tags = tags != null ? tags.trim() : "";
    }

    public int getConsecutiveBuildsBeforeTrigger() {
        return consecutiveBuildsBeforeTrigger == null ? 1 : Math.max(1, consecutiveBuildsBeforeTrigger);
    }

    @DataBoundSetter
    public void setConsecutiveBuildsBeforeTrigger(int consecutiveBuildsBeforeTrigger) {
        this.consecutiveBuildsBeforeTrigger = Math.max(1, consecutiveBuildsBeforeTrigger);
    }

    public boolean isTriggerOnSuccess() {
        return triggerOnSuccess;
    }

    @DataBoundSetter
    public void setTriggerOnSuccess(boolean triggerOnSuccess) {
        this.triggerOnSuccess = triggerOnSuccess;
    }

    public boolean isTriggerOnFailure() {
        return triggerOnFailure == null || triggerOnFailure;
    }

    @DataBoundSetter
    public void setTriggerOnFailure(boolean triggerOnFailure) {
        this.triggerOnFailure = triggerOnFailure;
    }

    public boolean isTriggerOnUnstable() {
        return triggerOnUnstable;
    }

    @DataBoundSetter
    public void setTriggerOnUnstable(boolean triggerOnUnstable) {
        this.triggerOnUnstable = triggerOnUnstable;
    }

    public boolean isTriggerOnAbort() {
        return triggerOnAbort;
    }

    @DataBoundSetter
    public void setTriggerOnAbort(boolean triggerOnAbort) {
        this.triggerOnAbort = triggerOnAbort;
    }

    public boolean isTriggerOnNotBuilt() {
        return triggerOnNotBuilt;
    }

    @DataBoundSetter
    public void setTriggerOnNotBuilt(boolean triggerOnNotBuilt) {
        this.triggerOnNotBuilt = triggerOnNotBuilt;
    }

    public boolean isResolveOnBackToNormal() {
        return resolveOnBackToNormal == null || resolveOnBackToNormal;
    }

    public boolean isIncludeConsoleLogTail() {
        return includeConsoleLogTail;
    }

    @DataBoundSetter
    public void setIncludeConsoleLogTail(boolean includeConsoleLogTail) {
        this.includeConsoleLogTail = includeConsoleLogTail;
    }

    public int getConsoleLogTailLines() {
        return consoleLogTailLines == null ? 200 : Math.max(1, consoleLogTailLines);
    }

    @DataBoundSetter
    public void setConsoleLogTailLines(int consoleLogTailLines) {
        this.consoleLogTailLines = Math.max(1, consoleLogTailLines);
    }

    public boolean isUseCustomSummary() {
        return useCustomSummary;
    }

    @DataBoundSetter
    public void setUseCustomSummary(boolean useCustomSummary) {
        this.useCustomSummary = useCustomSummary;
    }

    public @NonNull String getCustomSummary() {
        return customSummary == null ? "" : customSummary;
    }

    @DataBoundSetter
    public void setCustomSummary(String customSummary) {
        this.customSummary = customSummary;
    }

    @DataBoundSetter
    public void setResolveOnBackToNormal(boolean resolveOnBackToNormal) {
        this.resolveOnBackToNormal = resolveOnBackToNormal;
    }

    /**
     * Nothing here touches the workspace. Saying so lets Jenkins run this post-build action for a
     * build whose agent disconnected, instead of failing it with "no workspace" and marking a green
     * build FAILURE. When the build does have a workspace, {@link SimpleBuildStep} forwards that
     * variant of {@code perform} to the one below.
     */
    @Override
    public boolean requiresWorkspace() {
        return false;
    }

    /**
     * Runs only once the previous build has finished. The decision reads earlier builds: their
     * results, for the consecutive-builds count, and their open incident, to resolve it or to not
     * open a second one. This is Jenkins' default too, but the default its documentation tells new
     * plugins to replace with NONE, which here would let two concurrent builds each open an incident.
     */
    @Override
    public BuildStepMonitor getRequiredMonitorService() {
        return BuildStepMonitor.BUILD;
    }

    @Override
    public void perform(@NonNull Run<?, ?> run, @NonNull EnvVars env, @NonNull TaskListener listener)
            throws InterruptedException, IOException {
        PagerDutyV2Dispatcher.dispatch(run, env, new PagerDutyV2Dispatcher.Config(this), listener);
    }

    /**
     * Registers the notifier as a post-build action and backs its job configuration form: field
     * validation and the contents of its dropdowns.
     */
    @Extension
    @Symbol("pagerDutyV2Notifier")
    public static final class DescriptorImpl extends BuildStepDescriptor<Publisher> {
        /** Whether Tags are required in job configuration (controlled by global system config). */
        public boolean isTagsRequired() {
            return PagerDutyV2GlobalConfiguration.get().isRequireTags();
        }

        /**
         * Server-side validation on Save.
         * This prevents saving the job when the placeholder ("") is selected.
         */
        @Override
        public PagerDutyV2Notifier newInstance(@NonNull StaplerRequest2 req, @NonNull JSONObject formData)
                throws Descriptor.FormException {
            Object includeObj = formData.get("includeConsoleLogTail");
            if (includeObj instanceof JSONObject) {
                JSONObject o = (JSONObject) includeObj;
                formData.put("includeConsoleLogTail", true);
                if (o.has("consoleLogTailLines")) {
                    formData.put("consoleLogTailLines", o.get("consoleLogTailLines"));
                }
            }

            Object summaryObj = formData.get("useCustomSummary");
            if (summaryObj instanceof JSONObject) {
                JSONObject o = (JSONObject) summaryObj;
                formData.put("useCustomSummary", true);
                if (o.has("customSummary")) {
                    formData.put("customSummary", o.get("customSummary"));
                }
            }

            PagerDutyV2Notifier n = req.bindJSON(PagerDutyV2Notifier.class, formData);

            if (PagerDutyV2GlobalConfiguration.get().isRequireTags()
                    && n.getTags().trim().isEmpty()) {
                throw new Descriptor.FormException("Tags are required.", "tags");
            }

            String svc = n.getService().trim();
            List<String> choices = PagerDutyV2GlobalConfiguration.get().getServiceChoices();

            if (!choices.isEmpty()) {
                if (svc.isEmpty()) {
                    throw new Descriptor.FormException("Please select a service.", "service");
                }
                if (!choices.contains(svc)) {
                    throw new Descriptor.FormException(
                            "Service must be one of the values defined in System Configuration.", "service");
                }
            } else {
                if (svc.isEmpty()) {
                    throw new Descriptor.FormException("Service is required.", "service");
                }
            }

            return n;
        }

        public ListBoxModel doFillSeverityOnFailureItems(@QueryParameter String severityOnFailure) {
            String current =
                    severityOnFailure == null ? "" : severityOnFailure.trim().toLowerCase(Locale.ROOT);
            if (!PayloadBuilder.SEVERITIES.contains(current)) {
                current = "error";
            }

            ListBoxModel m = new ListBoxModel();
            for (String s : PayloadBuilder.SEVERITIES) {
                m.add(new ListBoxModel.Option(s, s, s.equals(current)));
            }
            return m;
        }

        /** Whether global service choices are configured (controls textbox vs dropdown in Jelly). */
        public boolean hasServiceChoices() {
            return !PagerDutyV2GlobalConfiguration.get().getServiceChoices().isEmpty();
        }

        /** Whether a sandbox routing key is configured globally (controls visibility of sandbox checkbox in Jelly). */
        public boolean hasSandboxRoutingKeyConfigured() {
            return PagerDutyV2GlobalConfiguration.get().hasSandboxRoutingKeyConfigured();
        }

        /**
         * Service dropdown populated from global configuration when defined. The list is the
         * administrators' configuration, so it is shown in the context of a job that the user can
         * see, such as its configuration page or its Pipeline Syntax page, and outside one only to
         * an administrator. Anyone else with Overall/Read sees just the current value.
         */
        @RequirePOST
        public ListBoxModel doFillServiceItems(@AncestorInPath Item item, @QueryParameter String service) {
            ListBoxModel m = new ListBoxModel();
            if (!canSeeServiceList(item)) {
                if (service != null && !service.isBlank()) {
                    m.add(service, service);
                }
                return m;
            }
            List<String> choices = PagerDutyV2GlobalConfiguration.get().getServiceChoices();

            m.add("-- select a service --", "");

            for (String c : choices) {
                m.add(c, c);
            }

            if (service != null && !service.isBlank()) {
                boolean found = false;
                for (ListBoxModel.Option o : m) {
                    if (service.equals(o.value)) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    ListBoxModel m2 = new ListBoxModel();
                    m2.add(service + " (current)", service);
                    m2.addAll(m);
                    m = m2;
                }
            }

            return m;
        }

        @RequirePOST
        public FormValidation doCheckService(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);

            List<String> choices = PagerDutyV2GlobalConfiguration.get().getServiceChoices();

            if (value == null || value.trim().isEmpty()) {
                if (!choices.isEmpty()) {
                    return FormValidation.error("Please select a service.");
                }
                return FormValidation.error("Service is required.");
            }

            String v = value.trim();
            if (!choices.isEmpty() && !choices.contains(v)) {
                return FormValidation.error("Service must be one of the values defined in System Configuration.");
            }

            return FormValidation.ok();
        }

        @RequirePOST
        public FormValidation doCheckTags(@AncestorInPath Item item, @QueryParameter String value) {
            checkConfigurePermission(item);
            if (PagerDutyV2GlobalConfiguration.get().isRequireTags()) {
                if (value == null || value.trim().isEmpty()) {
                    return FormValidation.error("Tags are required.");
                }
            }
            return FormValidation.ok();
        }

        private static void checkConfigurePermission(@CheckForNull Item item) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            } else {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            }
        }

        /**
         * Whether the service list may be shown. Item/Read rather than Configure, because Pipeline
         * authors, of multibranch jobs especially, write {@code pagerDutyV2Notifier} calls in jobs
         * they cannot configure.
         */
        private static boolean canSeeServiceList(@CheckForNull Item item) {
            return item != null ? item.hasPermission(Item.READ) : Jenkins.get().hasPermission(Jenkins.ADMINISTER);
        }

        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        @Override
        public String getDisplayName() {
            return "PagerDuty v2";
        }
    }
}
