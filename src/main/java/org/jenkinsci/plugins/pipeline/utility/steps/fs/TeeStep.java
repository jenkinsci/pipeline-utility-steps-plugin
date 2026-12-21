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

import hudson.AbortException;
import hudson.Extension;
import hudson.FilePath;
import hudson.console.ConsoleLogFilter;
import hudson.model.Run;
import hudson.remoting.Channel;
import hudson.remoting.RemoteOutputStream;
import hudson.remoting.VirtualChannel;
import hudson.slaves.SlaveComputer;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import jenkins.MasterToSlaveFileCallable;
import org.apache.commons.io.output.TeeOutputStream;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;

public class TeeStep extends Step {

    public final String file;

    @DataBoundConstructor
    public TeeStep(String file) {
        this.file = file;
    }

    @Override
    public StepExecution start(StepContext context) throws Exception {
        return new Execution(context, file);
    }

    private static final class TeeTail extends BodyExecutionCallback.TailCall {

        private static final long serialVersionUID = 1L;

        private final TeeFilter filter;

        TeeTail(TeeFilter filter) {
            this.filter = filter;
        }

        @Override
        protected void finished(StepContext sc) throws Exception {
            filter.close();
        }
    }

    private static class Execution extends StepExecution {

        private final String file;

        Execution(StepContext context, String file) {
            super(context);
            this.file = file;
        }

        @Override
        public boolean start() throws Exception {
            FilePath f = getContext().get(FilePath.class).child(file);
            TeeFilter filter = new TeeFilter(f);
            getContext().newBodyInvoker().
                withContext(BodyInvoker.mergeConsoleLogFilters(getContext().get(ConsoleLogFilter.class), filter)).
                withCallback(new TeeTail(filter)).
                start();
            return false;
        }

        private static final long serialVersionUID = 1;

    }

    private static class TeeFilter extends ConsoleLogFilter implements Serializable {

        private FilePath f;
        private String fileId;
        private long length;
        private String failure;
        private byte[] pending;
        private boolean transferredToRemote = false;
        private transient boolean allowGrowth;
        private transient OutputStream stream = null;
        private transient ControllerStream controllerStream;

        TeeFilter(FilePath f) {
            this.f = f;
        }

        @SuppressWarnings("rawtypes")
        @Override
        public synchronized OutputStream decorateLogger(Run build, final OutputStream logger)
                throws IOException, InterruptedException {
            open(null);
            return failure != null ? logger : new TeeOutputStream(logger, branch());
        }

        private static final long serialVersionUID = 1;

        // A polling step can keep its logger for the entire command. Resolve the current
        // stream on each write, including writes forwarded from an agent, on the controller.
        private OutputStream branch() {
            if (!f.isRemote()) {
                return stream;
            }
            if (controllerStream == null) {
                controllerStream = new ControllerStream();
            }
            return new RemoteOutputStream(controllerStream);
        }

        private final class ControllerStream extends OutputStream {
            private static final String BUFFER_FULL = "too much output while the agent was offline";

            // Durable task loggers can write one byte at a time. Batch up to the next flush
            // and use the same bounded buffer for controller output while offline.
            private final byte[] buffer = new byte[8192];
            private int count;

            @Override
            public void write(int b) throws IOException {
                synchronized (TeeFilter.this) {
                    if (count == buffer.length) {
                        flush();
                    }
                    if (count < buffer.length) {
                        buffer[count++] = (byte) b;
                    } else {
                        failure = BUFFER_FULL;
                    }
                }
            }

            @Override
            public void write(byte[] bytes, int off, int len) throws IOException {
                // Remoting forwards write(int) as a one-byte array.
                if (len == 1) {
                    write(bytes[off]);
                    return;
                }
                synchronized (TeeFilter.this) {
                    flush();
                    if (failure != null) {
                        return;
                    }
                    if (stream != null) {
                        append(bytes, off, len);
                    } else if (len <= buffer.length - count) {
                        System.arraycopy(bytes, off, buffer, count, len);
                        count += len;
                    } else {
                        failure = BUFFER_FULL;
                    }
                }
            }

            @Override
            public void flush() throws IOException {
                synchronized (TeeFilter.this) {
                    if (controllerStream != this) {
                        throw new IOException("tee is closed");
                    }
                    try {
                        open(null);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            }

            private void drain() throws IOException {
                if (count > 0) {
                    append(buffer, 0, count);
                    count = 0;
                }
            }

            private void append(byte[] bytes, int off, int len) throws IOException {
                try {
                    stream.write(bytes, off, len);
                    length += len;
                } catch (IOException e) {
                    failure = "could not write the complete capture";
                    throw e;
                }
            }
        }

        // A controller-side step (such as echo) may log before the next transfer to the agent.
        private void open(Channel target) throws IOException, InterruptedException {
            if (f.getChannel() instanceof Channel previous && previous.isClosingOrClosed()) {
                stream = null;
                // SlaveComputer.setChannel records the owner. A matching node name is insufficient.
                if (!(previous.getProperty(SlaveComputer.class) instanceof SlaveComputer computer)) {
                    return;
                }
                Channel current = computer.getChannel();
                if (current == null || current.isClosingOrClosed() || (target != null && target != current)) {
                    return;
                }
                f = new FilePath(current, f.getRemote());
            }
            if (target != null && f.isRemote() && target != f.getChannel()) {
                return; // FilePath.writeObject will reject this transfer.
            }
            if (failure != null) {
                return;
            }
            if (stream == null) {
                Capture capture = f.act(new CreateRemoteStreamCallable(fileId, length, allowGrowth));
                if (capture == null) {
                    // A failed log decorator may be skipped, and a failed transfer may be retried
                    // indefinitely. Let the body finish logging to the console and fail tee itself.
                    failure = "capture file is missing or has changed";
                    return;
                }
                fileId = capture.id();
                stream = capture.stream();
                length = capture.length();
                allowGrowth = false;
            }
            if (controllerStream != null) {
                controllerStream.drain();
            }
        }

        synchronized void close() throws IOException, InterruptedException {
            if (fileId != null || controllerStream != null || stream != null) {
                open(null);
                controllerStream = null;
                if (stream != null) {
                    stream.close();
                    stream = null;
                } else if (failure == null) {
                    failure = "agent is offline";
                }
            }
            if (failure != null) {
                throw new AbortException("Cannot resume tee: " + failure + ": " + f);
            }
        }

        private synchronized void writeObject(ObjectOutputStream oos) throws IOException, InterruptedException {
            /*
              This gets called either to serialize to allow resume or to transfer to a remote.
              When resuming, the stream gets recreated as and when needed.
              When transferring the stream needs to transfer as well.

              The transferredToRemote is used to detect whether the stream got serialized as well
              which is also guaranteeing backward compatibility when resuming after plug-in upgrade.
             */
            Channel target = Channel.current();
            if (target != null) {
                open(target);
            } else if (controllerStream != null && controllerStream.count > 0) {
                pending = Arrays.copyOf(controllerStream.buffer, controllerStream.count);
            }
            transferredToRemote = target != null;
            try {
                oos.defaultWriteObject();
                if (transferredToRemote) {
                    oos.writeObject(failure != null ? null : branch());
                }
            } finally {
                transferredToRemote = false;
                pending = null;
            }
        }

        private void readObject(ObjectInputStream ois) throws IOException, ClassNotFoundException {
            ois.defaultReadObject();
            if (pending != null) {
                // Only replay pending output if the file is still at the saved offset.
                controllerStream = new ControllerStream();
                System.arraycopy(pending, 0, controllerStream.buffer, 0, pending.length);
                controllerStream.count = pending.length;
                pending = null;
            } else {
                // A running step may have written more since the last Pipeline checkpoint.
                allowGrowth = !transferredToRemote;
            }
            // Reset the transferredToRemote to ensure it doesn't get stored for resuming later.
            boolean saveStream = transferredToRemote;
            transferredToRemote = false;
            if (saveStream) {
                // Transferred, so the stream got transferred as well.
                stream = (OutputStream) ois.readObject();
            }
        }

    }

    private record Capture(String id, long length, RemoteOutputStream stream) implements Serializable {}

    private static final class CreateRemoteStreamCallable extends MasterToSlaveFileCallable<Capture> {
        private static final long serialVersionUID = 1L;
        private final String expectedId;
        private final long expectedLength;
        private final boolean allowGrowth;

        CreateRemoteStreamCallable(String expectedId, long expectedLength, boolean allowGrowth) {
            this.expectedId = expectedId;
            this.expectedLength = expectedLength;
            this.allowGrowth = allowGrowth;
        }

        private static String fileId(BasicFileAttributes attributes) {
            Object key = attributes.fileKey();
            // Fall back to creation time on file systems without a key, such as Windows.
            return key != null ? key.toString() : attributes.creationTime().toString();
        }

        private boolean matches(BasicFileAttributes attributes) {
            return expectedId == null || (expectedId.equals(fileId(attributes))
                    && (allowGrowth ? attributes.size() >= expectedLength : attributes.size() == expectedLength));
        }

        @Override
        public Capture invoke(File f, VirtualChannel channel) throws IOException {
            try {
                Path path = f.getAbsoluteFile().toPath();
                if (expectedId == null) {
                    Path parent = path.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                } else if (!matches(Files.readAttributes(path, BasicFileAttributes.class))) {
                    return null;
                }
                OutputStream out = expectedId == null
                        ? Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                        : Files.newOutputStream(path, StandardOpenOption.APPEND);
                try {
                    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                    if (!matches(attributes)) {
                        out.close();
                        return null;
                    }
                    return new Capture(fileId(attributes), attributes.size(), new RemoteOutputStream(out));
                } catch (IOException e) {
                    out.close();
                    throw e;
                }
            } catch (NoSuchFileException e) {
                if (expectedId != null) {
                    return null;
                }
                throw e;
            } catch (InvalidPathException e) {
                throw new IOException(e);
            }
        }
    }

    @Extension
    public static class DescriptorImpl extends StepDescriptor {

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Collections.singleton(FilePath.class);
        }

        @Override
        public String getFunctionName() {
            return "tee";
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return true;
        }

        @Override
        public String getDisplayName() {
            return "Tee output to file";
        }

    }

}
