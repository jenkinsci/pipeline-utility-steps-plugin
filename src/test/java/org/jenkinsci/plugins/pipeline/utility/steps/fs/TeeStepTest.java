/*
 * The MIT License
 *
 * Copyright 2017 CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package org.jenkinsci.plugins.pipeline.utility.steps.fs;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.stringContainsInOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import hudson.Functions;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.jenkinsci.plugins.workflow.steps.durable_task.DurableTaskStep;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class TeeStepTest {

    @SuppressWarnings("unused")
    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void smokes() throws Throwable {
        sessions.then(r -> {
            r.createSlave("remote", null, null);
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            // Remote FS gets blown away during restart, alas; need JenkinsRule utility for stable agent workspace:
            p.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition(
                    "WS", r.jenkins.getWorkspaceFor(p).getRemote())));
            p.setDefinition(new CpsFlowDefinition(
                    """
                                node('remote') {
                                  dir(params.WS) {
                                    tee('x.log') {
                                      echo 'first message'
                                      semaphore 'wait'
                                      echo 'second message'
                                      if (isUnix()) {sh 'true'} else {bat 'rem'}
                                    }
                                    echo(/got: ${readFile('x.log').trim().replaceAll('\\\\s+', ' ').replace(pwd(), 'WS')}/)
                                  }
                                }""",
                    true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", b);
        });
        sessions.then(r -> {
            SemaphoreStep.success("wait/1", null);
            WorkflowRun b = r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            r.assertBuildStatus(Result.SUCCESS, r.waitForCompletion(b));
            assertThat(
                    JenkinsRule.getLog(b),
                    stringContainsInOrder(
                            "got: first message second message", Functions.isWindows() ? "WS>rem" : "+ true"));
        });
    }

    private static final String SHELL = """
            def status = isUnix() ? sh(script: '#!/bin/sh\\necho after\\nexit 7', returnStatus: true)
                                  : bat(script: '@echo off\\necho after\\nexit /b 7', returnStatus: true)
            assert status == 7
            """;

    private static WorkflowRun reconnect(JenkinsRule r, String steps) throws Exception {
        return reconnect(r, "", steps);
    }

    private static WorkflowRun reconnect(JenkinsRule r, String whileOffline, String steps) throws Exception {
        var agent = r.createSlave("remote", null, null);
        WorkflowJob p = r.createProject(WorkflowJob.class, "p");
        p.setDefinition(new CpsFlowDefinition(
                """
                        node('remote') {
                          tee('x.log') {
                            echo 'before'
                            semaphore 'disconnect'
                            %s
                            semaphore 'reconnect'
                            %s
                          }
                        }""".formatted(whileOffline, steps),
                true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("disconnect/1", b);
        r.disconnectSlave(agent);
        SemaphoreStep.success("disconnect/1", null);
        SemaphoreStep.waitForStart("reconnect/1", b);
        r.waitOnline(agent);
        return b;
    }

    private static Stream<Arguments> agentReconnect() {
        return Stream.of(
                Arguments.of("", "", "before"),
                Arguments.of("", SHELL, "before after"),
                Arguments.of("", "echo 'after'", "before after"),
                Arguments.of("", "echo 'middle'\n" + SHELL, "before middle after"),
                Arguments.of("echo 'during'", "echo 'after'", "before during after"));
    }

    @ParameterizedTest
    @MethodSource
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void agentReconnect(String whileOffline, String steps, String expected) throws Throwable {
        sessions.then(r -> {
            WorkflowRun b = reconnect(r, whileOffline, steps);
            SemaphoreStep.success("reconnect/1", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(b));
            var file = r.jenkins.getNode("remote").getWorkspaceFor(b.getParent()).child("x.log");
            assertEquals(expected, file.readToString().trim().replaceAll("\\s+", " "));
        });
    }

    @Test
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void offlineBufferFull() throws Throwable {
        sessions.then(r -> {
            WorkflowRun b = reconnect(r, "echo('x' * 8193)", "echo 'still-on-console'");
            SemaphoreStep.success("reconnect/1", null);
            r.assertBuildStatus(Result.FAILURE, r.waitForCompletion(b));
            r.assertLogContains("too much output while the agent was offline", b);
            r.assertLogContains("still-on-console", b);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "replaced", "truncated"})
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void lostCapture(String change) throws Throwable {
        sessions.then(r -> {
            WorkflowRun b = reconnect(r, SHELL);
            var ws = r.jenkins.getNode("remote").getWorkspaceFor(b.getParent());
            var file = ws.child("x.log");
            String original = file.readToString();
            assertEquals("before", original.trim());
            // Where file keys are available, distinguish files even when their lengths match.
            String replacement = Functions.isWindows() ? "replacement" : original.replace("before", "other!");
            switch (change) {
                case "missing" -> file.delete();
                case "replaced" -> {
                    file.renameTo(ws.child("old.log"));
                    file.write(replacement, "UTF-8");
                }
                case "truncated" -> file.write("", "UTF-8");
            }
            SemaphoreStep.success("reconnect/1", null);
            r.assertBuildStatus(Result.FAILURE, r.waitForCompletion(b));
            r.assertLogContains("Cannot resume tee", b);
            if (change.equals("missing")) {
                assertFalse(file.exists());
            } else {
                assertEquals(change.equals("replaced") ? replacement : "", file.readToString());
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisabledOnOs(OS.WINDOWS)
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void reconnectDuringShell(boolean useWatching) throws Throwable {
        boolean watching = DurableTaskStep.USE_WATCHING;
        long interval = DurableTaskStep.WATCHING_RECURRENCE_PERIOD;
        try {
            DurableTaskStep.USE_WATCHING = useWatching;
            DurableTaskStep.WATCHING_RECURRENCE_PERIOD = 1000;
            sessions.then(r -> {
                var agent = r.createSlave("remote", null, null);
                WorkflowJob p = r.createProject(WorkflowJob.class, "p");
                p.setDefinition(new CpsFlowDefinition(
                        """
                        node('remote') {
                          tee('x.log') {
                            def status = sh(returnStatus: true, script: '''#!/bin/sh
                        echo before-reconnect
                        i=0
                        while [ "$i" -lt 60 ]; do
                          if [ -f finish ]; then
                            echo after-reconnect
                            exit 7
                          fi
                          i=$((i + 1))
                          sleep 1
                        done
                        exit 1
                        ''')
                            assert status == 7
                          }
                          def capture = readFile('x.log')
                          assert capture.count('before-reconnect') == 1
                          assert capture.count('after-reconnect') == 1
                        }""",
                        true));
                var build = p.scheduleBuild2(0);
                WorkflowRun b = build.waitForStart();
                r.waitForMessage("before-reconnect", b);
                r.disconnectSlave(agent);
                r.waitOnline(agent);
                agent.getWorkspaceFor(p).child("finish").touch(0);
                r.assertBuildStatusSuccess(build.get(60, TimeUnit.SECONDS));
            });
        } finally {
            DurableTaskStep.WATCHING_RECURRENCE_PERIOD = interval;
            DurableTaskStep.USE_WATCHING = watching;
        }
    }

    @Test
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void differentAgentAfterDisconnect() throws Throwable {
        sessions.then(r -> {
            r.createSlave("other", null, null);
            WorkflowRun b = reconnect(r, "node('other') { if (isUnix()) { sh 'true' } else { bat 'rem' } }");
            SemaphoreStep.success("reconnect/1", null);
            r.assertBuildStatus(Result.FAILURE, r.waitForCompletion(b));
            r.assertLogContains("Can't send a remote FilePath to a different remote channel", b);
        });
    }

    @Test
    @Issue({"JENKINS-54346", "JENKINS-55505"})
    void closed() throws Throwable {
        sessions.then(r -> {
            r.createSlave("remote", null, null);
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                    """
                            node('remote') {
                              tee('x.log') {
                                echo 'first message'
                              }
                              if (isUnix()) {sh 'rm x.log'} else {bat 'del x.log'}
                              writeFile file: 'x.log', text: 'second message'
                              echo(/got: ${readFile('x.log').trim().replaceAll('\\\\s+', ' ')}/)
                            }""",
                    true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            r.assertBuildStatus(Result.SUCCESS, r.waitForCompletion(b));
            r.assertLogContains("got: second message", b);
        });
    }

    @Test
    @Issue({"JENKINS-55505"})
    void closedMultiple() throws Throwable {
        sessions.then(r -> {
            r.createSlave("remote", null, null);
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                    """
                            node('remote') {
                              tee('x.log') {
                                if (isUnix()) { sh 'echo first message' } else { bat 'echo first message' }
                                semaphore 'wait'
                                if (isUnix()) { sh 'echo second message' } else { bat 'echo second message' }
                              }
                              if (isUnix()) {sh 'rm x.log'} else {bat 'del x.log'}
                              writeFile file: 'x.log', text: 'third message'
                              echo(/got: ${readFile('x.log').trim().replaceAll('\\\\s+', ' ')}/)
                            }""",
                    true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("wait/1", b);
        });

        sessions.then(r -> {
            SemaphoreStep.success("wait/1", null);
            WorkflowRun b = r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
            r.assertBuildStatus(Result.SUCCESS, r.waitForCompletion(b));
            r.assertLogContains("got: third message", b);
        });
    }

    @Test
    void configRoundtrip() throws Throwable {
        sessions.then(r -> {
            TeeStep s = new TeeStep("x.log");
            StepConfigTester t = new StepConfigTester(r);
            r.assertEqualDataBoundBeans(s, t.configRoundTrip(s));
        });
    }
}
