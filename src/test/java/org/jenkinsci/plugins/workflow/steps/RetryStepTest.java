package org.jenkinsci.plugins.workflow.steps;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.User;
import hudson.model.queue.QueueTaskFuture;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import jenkins.model.InterruptedBuildAction;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.flow.ErrorCondition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.steps.input.InputAction;
import org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * Tests {@link RetryStep}.
 */
@WithJenkins
class RetryStepTest {

    @SuppressWarnings("unused")
    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    private JenkinsRule r;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        r = rule;
    }

    @Test
    void smokes() throws Exception {
        WorkflowJob p = r.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                        int i = 0;
                        retry(3) {
                            println 'Trying!'
                            if (i++ < 2) error('oops');
                            println 'Done!'
                        }
                        println 'Over!'""", true));

        QueueTaskFuture<WorkflowRun> f = p.scheduleBuild2(0);
        WorkflowRun b = r.assertBuildStatusSuccess(f);

        String log = JenkinsRule.getLog(b);
        r.assertLogNotContains("\tat ", b);

        int idx = 0;
        for (String msg : new String[] {
            "Trying!", "oops", "Retrying", "Trying!", "oops", "Retrying", "Trying!", "Done!", "Over!",
        }) {
            idx = log.indexOf(msg, idx + 1);
            assertTrue(idx != -1, msg + " not found");
        }

        idx = 0;
        for (String msg : new String[] {
            "[Pipeline] retry",
            "[Pipeline] {",
            "[Pipeline] }",
            "[Pipeline] {",
            "[Pipeline] }",
            "[Pipeline] {",
            "[Pipeline] }",
            "[Pipeline] // retry",
        }) {
            idx = log.indexOf(msg, idx + 1);
            assertTrue(idx != -1, msg + " not found");
        }
    }

    @Issue("JENKINS-41276")
    @Test
    void abortShouldNotRetry() throws Exception {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        WorkflowJob p = r.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                "int count = 0; retry(3) { echo 'trying '+(count++); semaphore 'start'; echo 'NotHere' } echo 'NotHere'",
                true));
        final WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("start/1", b);
        try (ACLContext context = ACL.as(User.getById("dev", true))) {
            b.getExecutor().doStop();
        }
        r.assertBuildStatus(Result.ABORTED, r.waitForCompletion(b));
        r.assertLogContains("trying 0", b);
        r.assertLogContains("Aborted by dev", b);
        r.assertLogNotContains("trying 1", b);
        r.assertLogNotContains("trying 2", b);
        r.assertLogNotContains("NotHere", b);
    }

    @Issue("JENKINS-44379")
    @Test
    void inputAbortShouldNotRetry() throws Exception {
        WorkflowJob p = r.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                int count = 0
                retry(3) {
                  echo 'trying '+(count++)
                  input id: 'InputX', message: 'OK?', ok: 'Yes'
                }
                """, true));

        QueueTaskFuture<WorkflowRun> queueTaskFuture = p.scheduleBuild2(0);
        WorkflowRun run = queueTaskFuture.getStartCondition().get();
        CpsFlowExecution execution =
                (CpsFlowExecution) run.getExecutionPromise().get();

        while (run.getAction(InputAction.class) == null) {
            execution.waitForSuspension();
        }

        InputAction inputAction = run.getAction(InputAction.class);
        InputStepExecution is = inputAction.getExecution("InputX");
        HtmlPage page = r.createWebClient().getPage(run, inputAction.getUrlName());

        r.submit(page.getFormByName(is.getId()), "abort");
        assertEquals(0, inputAction.getExecutions().size());
        queueTaskFuture.get();

        r.assertBuildStatus(Result.ABORTED, r.waitForCompletion(run));

        r.assertLogContains("trying 0", run);
        r.assertLogNotContains("trying 1", run);
        r.assertLogNotContains("trying 2", run);
    }

    @Test
    void stackTraceOnError() throws Exception {
        WorkflowJob p = r.jenkins.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition("""
                                def count = 0
                                retry(2) {
                                  count += 1
                                  echo 'Try #' + count
                                  if (count == 1) {
                                    throw new Exception('foo')
                                  }
                                  echo 'Done!'
                                }
                                """, true));

        WorkflowRun run = r.buildAndAssertSuccess(p);
        r.assertLogContains("Try #1", run);
        r.assertLogContains("ERROR: Execution failed", run);
        r.assertLogContains("java.lang.Exception: foo", run);
        r.assertLogContains("\tat ", run);
        r.assertLogContains("Try #2", run);
        r.assertLogContains("Done!", run);
    }

    @Issue("JENKINS-60354")
    @Test
    void downstreamBuildFailureShouldRetry() throws Exception {
        WorkflowJob ds = r.createProject(WorkflowJob.class, "ds");
        ds.setDefinition(new CpsFlowDefinition("error 'oops!'", true));
        WorkflowJob us = r.createProject(WorkflowJob.class, "us");
        us.setDefinition(new CpsFlowDefinition("""
                int count = 1
                retry(3) {
                  echo "trying ${count++}"
                  build 'ds'
                }
                """, true));
        WorkflowRun b = r.assertBuildStatus(Result.FAILURE, us.scheduleBuild2(0));
        r.assertLogContains("trying 1", b);
        r.assertLogContains("trying 2", b);
        r.assertLogContains("trying 3", b);
    }

    @Issue("JENKINS-44379")
    @Test
    void shouldNotRetryAfterOuterTimeout() throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition("""
                                int count = 0
                                timeout(time: 5, unit: 'SECONDS') {
                                  retry(3) {
                                    echo 'try ' + count++
                                    sleep 15
                                    error 'failure'
                                  }
                                }
                                """, true));

        WorkflowRun run = r.buildAndAssertStatus(Result.ABORTED, p);
        r.assertLogContains("Timeout has been exceeded", run);
        r.assertLogContains("try 0", run);
        r.assertLogNotContains("try 1", run);
        r.assertLogNotContains("try 2", run);
    }

    @Issue("JENKINS-51454")
    @Test
    void shouldRetryAfterInnerTimeout() throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition("""
                                int count = 0
                                retry(3) {
                                  timeout(time: 5, unit: 'SECONDS') {
                                    echo 'try ' + count++
                                    sleep 15
                                    error 'failure'
                                  }
                                }
                                """, true));

        WorkflowRun run = r.buildAndAssertStatus(Result.ABORTED, p);
        r.assertLogContains("Timeout has been exceeded", run);
        r.assertLogContains("try 0", run);
        r.assertLogContains("try 1", run);
        r.assertLogContains("try 2", run);
    }

    @Test
    void recoveredInterruptionIsNotRecorded() throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition("""
                                int count = 0
                                retry(3) {
                                  timeout(time: 1, unit: 'SECONDS') {
                                    if (count++ < 2) {
                                      sleep 15
                                    }
                                  }
                                }
                                """, true));

        WorkflowRun run = r.buildAndAssertSuccess(p);
        assertEquals(2, JenkinsRule.getLog(run).split("Timeout has been exceeded", -1).length - 1);
        assertThat(run.getActions(InterruptedBuildAction.class), empty());
    }

    @Test
    void finalInterruptionIsRecorded() throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition("retry(2) { timeout(time: 1, unit: 'SECONDS') { sleep 15 } }", true));

        WorkflowRun run = r.buildAndAssertStatus(Result.ABORTED, p);
        assertThat(run.getActions(InterruptedBuildAction.class), hasSize(1));
    }

    @Issue("JENKINS-49707")
    @Test
    void conditions() throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("MSG")));
        p.setDefinition(new CpsFlowDefinition(
                "int i = 0; retry(count: 2, conditions: [nonfatal()]) {if (i++ == 0) {error MSG} else {echo 'ok'}}",
                true));
        r.assertBuildStatusSuccess(
                p.scheduleBuild2(0, new ParametersAction(new StringParameterValue("MSG", "just a warning"))));
        r.assertBuildStatus(
                Result.FAILURE,
                p.scheduleBuild2(0, new ParametersAction(new StringParameterValue("MSG", "fatal error"))));
    }

    @SuppressWarnings("unused")
    public static final class MyCondition extends ErrorCondition {

        @DataBoundConstructor
        public MyCondition() {}

        @Override
        public boolean test(Throwable error, StepContext context) throws IOException, InterruptedException {
            return !error.getMessage().contains("fatal");
        }

        @SuppressWarnings("unused")
        @Symbol("nonfatal")
        @TestExtension("conditions")
        public static final class DescriptorImpl extends ErrorConditionDescriptor {}
    }
}
