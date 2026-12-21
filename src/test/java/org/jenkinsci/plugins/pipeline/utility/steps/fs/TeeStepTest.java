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

import hudson.Functions;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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

    @Test
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void agentReconnect() throws Throwable {
        sessions.then(r -> {
            var agent = r.createSlave("remote", null, null);
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                    """
                            node('remote') {
                              tee('x.log') {
                                echo 'before'
                                semaphore 'reconnect'
                                def status = isUnix() ? sh(script: '#!/bin/sh\\necho after\\nexit 7', returnStatus: true)
                                                      : bat(script: '@echo off\\necho after\\nexit /b 7', returnStatus: true)
                                assert status == 7
                              }
                              echo(/got: ${readFile('x.log').trim().replaceAll('\\\\s+', ' ')}/)
                            }""",
                    true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("reconnect/1", b);
            r.disconnectSlave(agent);
            r.waitOnline(agent);
            SemaphoreStep.success("reconnect/1", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(b));
            r.assertLogContains("got: before after", b);
        });
    }

    @Test
    @Issue("https://github.com/jenkinsci/pipeline-utility-steps-plugin/issues/514")
    void differentAgentAfterDisconnect() throws Throwable {
        sessions.then(r -> {
            var agent = r.createSlave("remote", null, null);
            r.createSlave("other", null, null);
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition(
                    """
                            node('remote') {
                              tee('x.log') {
                                semaphore 'disconnect'
                                node('other') {
                                  if (isUnix()) { sh 'true' } else { bat 'rem' }
                                }
                              }
                            }""",
                    true));
            WorkflowRun b = p.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("disconnect/1", b);
            r.disconnectSlave(agent);
            r.waitOnline(agent);
            SemaphoreStep.success("disconnect/1", null);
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
