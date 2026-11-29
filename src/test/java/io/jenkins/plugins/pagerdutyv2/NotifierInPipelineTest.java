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

import hudson.EnvVars;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.util.List;
import java.util.Set;
import jenkins.tasks.SimpleBuildStep;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * The post-build action called from a Pipeline as {@code pagerDutyV2Notifier(...)}. It decides from
 * the build's result, which a Pipeline only has once something sets it.
 */
@WithJenkins
class NotifierInPipelineTest {

    @Test
    void aBuildWithoutAResultSendsNothingAndSaysWhy(JenkinsRule j) throws Exception {
        try (FakeEventsApi api = new FakeEventsApi()) {
            api.configurePlugin("rk_test");
            WorkflowJob job = j.createProject(WorkflowJob.class, "notifier-in-pipeline");
            job.setDefinition(new CpsFlowDefinition(
                    "currentBuild.result = 'FAILURE'; pagerDutyV2Notifier(service: 'svc')", true));
            WorkflowRun failed = j.buildAndAssertStatus(Result.FAILURE, job);
            job.setDefinition(new CpsFlowDefinition("pagerDutyV2Notifier(service: 'svc')", true));
            WorkflowRun noResult = j.buildAndAssertSuccess(job);
            job.setDefinition(new CpsFlowDefinition(
                    "currentBuild.result = 'SUCCESS'; pagerDutyV2Notifier(service: 'svc')", true));
            WorkflowRun green = j.buildAndAssertSuccess(job);

            j.assertLogContains("[pagerduty-v2] Trigger sent", failed);
            j.assertLogContains("[pagerduty-v2] The build has no result yet, so there is nothing to send.", noResult);
            j.assertLogContains("[pagerduty-v2] Resolve sent", green);
            assertEquals(
                    List.of("trigger", "resolve"),
                    api.events().stream().map(e -> e.get("event_action")).toList());
        }
    }

    /**
     * Stands in for workflow-basic-steps' {@code step} metastep, which is what runs a {@code
     * pagerDutyV2Notifier(...)} call in a Pipeline, because that plugin is not a test dependency.
     * Like CoreStep, it hands a step that needs no workspace the build, its environment and its log.
     */
    public static final class CoreStepStandIn extends Step {
        private final SimpleBuildStep delegate;

        @DataBoundConstructor
        public CoreStepStandIn(SimpleBuildStep delegate) {
            this.delegate = delegate;
        }

        public SimpleBuildStep getDelegate() {
            return delegate;
        }

        @Override
        public StepExecution start(StepContext context) {
            return new Execution(delegate, context);
        }

        private static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
            private static final long serialVersionUID = 1L;
            private final transient SimpleBuildStep delegate;

            Execution(SimpleBuildStep delegate, StepContext context) {
                super(context);
                this.delegate = delegate;
            }

            @Override
            protected Void run() throws Exception {
                delegate.perform(
                        getContext().get(Run.class),
                        getContext().get(EnvVars.class),
                        getContext().get(TaskListener.class));
                return null;
            }
        }

        /** Registers the stand-in as the {@code step} metastep, for this test class only. */
        @TestExtension
        public static final class DescriptorImpl extends StepDescriptor {
            @Override
            public String getFunctionName() {
                return "step";
            }

            @Override
            public String getDisplayName() {
                return "General Build Step (test stand-in)";
            }

            @Override
            public boolean isMetaStep() {
                return true;
            }

            @Override
            public Set<? extends Class<?>> getRequiredContext() {
                return Set.of(Run.class, EnvVars.class, TaskListener.class);
            }
        }
    }
}
