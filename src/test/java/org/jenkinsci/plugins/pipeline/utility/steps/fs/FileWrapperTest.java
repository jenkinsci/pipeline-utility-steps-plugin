/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016 CloudBees Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.jenkinsci.plugins.pipeline.utility.steps.fs;

import hudson.FilePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.Issue;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link FileWrapper}.
 */
class FileWrapperTest {

    @TempDir
    private Path temp;

    @Test
    void pathIsRelativeToBase() throws Exception {
        FilePath base = new FilePath(temp.toFile());
        FilePath file = base.child("a").child("1.txt");
        file.write("Who rules the world? Girls!", "UTF-8");

        assertEquals("a/", new FileWrapper(base, file.getParent()).getPath());
        assertEquals("a/1.txt", new FileWrapper(base, file).getPath().replace('\\', '/'));
    }

    @Issue("JENKINS-68653")
    @Test
    void pathIsRelativeToRoot() throws Exception {
        FilePath root = new FilePath(temp.getRoot().toFile());
        String name = temp.getName(0).toString();

        assertEquals(name + "/", new FileWrapper(root, root.child(name)).getPath());
    }
}
