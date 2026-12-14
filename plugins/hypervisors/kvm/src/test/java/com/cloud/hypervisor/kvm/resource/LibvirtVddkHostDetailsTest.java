/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package com.cloud.hypervisor.kvm.resource;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.cloud.agent.api.ReadyAnswer;
import com.cloud.agent.api.ReadyCommand;
import com.cloud.agent.properties.AgentProperties;
import com.cloud.agent.properties.AgentPropertiesFileHandler;
import com.cloud.host.Host;
import com.cloud.hypervisor.kvm.resource.wrapper.LibvirtReadyCommandWrapper;
import com.cloud.utils.script.Script;

public class LibvirtVddkHostDetailsTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final LibvirtComputingResource host = Mockito.spy(new LibvirtComputingResource());

    private String installation(String name) throws IOException {
        Path root = folder.newFolder().toPath();
        Path library = Files.createFile(Files.createDirectory(root.resolve("lib64")).resolve(name));
        Files.createSymbolicLink(library.resolveSibling("libvixDiskLib.so"), library.getFileName());
        return root.toString();
    }

    private Map<String, String> report(boolean conversion) {
        Map<String, String> details = new HashMap<>();
        host.populateConversionHostDetails(details, conversion);
        return details;
    }

    private void assertFlags(Map<String, String> details, boolean vddk, boolean copy, boolean inPlace, boolean copyRbd, boolean directRbd) {
        assertEquals(Boolean.toString(vddk), details.get(Host.HOST_VDDK_SUPPORT));
        assertEquals(Boolean.toString(copy), details.get(Host.HOST_VDDK_BLOCKCOPY_SUPPORT));
        assertEquals(Boolean.toString(inPlace), details.get(Host.HOST_VDDK_BLOCKCOPY_INPLACE_FINALIZATION_SUPPORT));
        assertEquals(Boolean.toString(copyRbd), details.get(Host.HOST_VDDK_BLOCKCOPY_RBD_SUPPORT));
        assertEquals(Boolean.toString(directRbd), details.get(Host.HOST_VDDK_RBD_DIRECT_IMPORT_SUPPORT));
    }

    @Test
    public void noFallbackForMissingOrInvalidRoot() throws IOException {
        Path root = folder.newFolder().toPath();
        Path lib64 = Files.createDirectory(root.resolve("lib64"));
        Files.createFile(lib64.resolve("libvixDiskLib.so.bak"));
        Files.createFile(lib64.resolve("libvixDiskLib.software"));
        Files.createDirectory(lib64.resolve("libvixDiskLib.so.8"));
        Files.createSymbolicLink(lib64.resolve("libvixDiskLib.so"), lib64.resolve("missing"));
        String valid = installation("libvixDiskLib.so.9");
        doReturn(true).when(host).hostSupportsVirtV2vInPlace();
        doReturn(true).when(host).hostSupportsQemuRbd();
        try (MockedStatic<Script> scripts = Mockito.mockStatic(Script.class)) {
            for (String path : new String[] {null, "", "  "}) {
                host.configureVddkLibDir(path);
                assertNull(host.getVddkLibDir());
                assertFlags(report(true), false, false, false, false, false);
            }
            verify(host, never()).isVddkLibDirValid(Mockito.anyString());
            for (String path : new String[] {"invalid\0path", root.resolve("missing").toString(), folder.newFolder().getPath(),
                    root.toString(), Path.of(valid, "lib64").toString()}) {
                host.configureVddkLibDir(path);
                Map<String, String> details = report(true);
                assertFalse(details.containsKey(Host.HOST_VDDK_LIB_DIR));
                assertFalse(details.containsKey(Host.HOST_VDDK_VERSION));
                assertFlags(details, false, false, false, false, false);
                assertFalse(host.hostSupportsVddk(null));
            }
            scripts.verifyNoInteractions();
            verify(host, never()).runNbdkitVddkDumpPlugin(Mockito.any());
        }
    }

    @Test
    public void requiresUnversionedSymlinkToRegularFileEvenWhenVersionedLibraryExists() throws IOException {
        Path root = folder.newFolder().toPath();
        Path lib = Files.createDirectory(root.resolve("lib64"));
        Path target = Files.createFile(lib.resolve("libvixDiskLib.so.8"));
        Path link = lib.resolve("libvixDiskLib.so");
        host.configureVddkLibDir(root.toString());
        assertNull(host.getVddkLibDir());
        Files.createFile(link);
        assertFalse(host.isNbdkitVddkPluginUsable(root.toString()));
        Files.delete(link);
        Files.createSymbolicLink(link, lib);
        assertFalse(host.isNbdkitVddkPluginUsable(root.toString()));
        Files.delete(link);
        Files.createSymbolicLink(link, link.getFileName());
        assertFalse(host.isNbdkitVddkPluginUsable(root.toString()));
        Files.delete(link);
        Files.createSymbolicLink(link, target.getFileName());
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            assertFlags(report(true), false, false, false, false, false);
            verify(host, never()).runNbdkitVddkDumpPlugin(Mockito.any());
            host.configureVddkLibDir(root.toString());
            doReturn("vddk_library_version=8").when(host).runNbdkitVddkDumpPlugin(root.toString());
            assertFlags(report(true), true, true, true, true, true);
        }
    }

    @Test
    public void explicitChecksAndHostReportAgreeForSymlinkedLibrary() throws IOException {
        Path root = folder.newFolder().toPath();
        Path lib = Files.createDirectory(root.resolve("lib"));
        Files.createSymbolicLink(root.resolve("lib64"), lib.getFileName());
        Path library = Files.createFile(lib.resolve("libvixDiskLib.so.8.0.3"));
        Files.createSymbolicLink(lib.resolve("libvixDiskLib.so.8"), library.getFileName());
        Files.createSymbolicLink(lib.resolve("libvixDiskLib.so"), Path.of("libvixDiskLib.so.8"));
        host.configureVddkLibDir(root.toString());
        doReturn(true).when(host).hostSupportsInstanceConversion();
        doReturn("vddk_library_version=8").when(host).runNbdkitVddkDumpPlugin(root.toString());
        try (MockedStatic<Script> scripts = Mockito.mockStatic(Script.class)) {
            scripts.when(() -> Script.runSimpleBashScriptForExitValue(LibvirtComputingResource.QEMU_IO_SUPPORTED_CHECK_CMD)).thenReturn(1);
            Map<String, String> details = report(true);
            assertEquals("8", host.getVddkVersion());
            assertFlags(details, host.hostSupportsVddk(), host.hostSupportsVddkBlockCopy(), host.hostSupportsVddkBlockCopyInPlaceFinalization(),
                    host.hostSupportsVddkBlockCopyRbd(), host.hostSupportsVddkRbdDirectImport());
            host.configureVddkLibDir(null);
            assertNull(host.getVddkVersion());
        }
    }

    @Test
    public void oneProbePerReportTracksLibraryChangesAndRemoval() throws IOException {
        String root = installation("libvixDiskLib.so.8.0");
        Path library = Path.of(root, "lib64", "libvixDiskLib.so.8.0");
        host.configureVddkLibDir(" " + root + " ");
        doReturn("vddk_library_version=8\n", "vddk_library_version=9\n").when(host).runNbdkitVddkDumpPlugin(root);
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            Map<String, String> first = report(true);
            assertEquals(root, first.get(Host.HOST_VDDK_LIB_DIR));
            assertEquals("8", first.get(Host.HOST_VDDK_VERSION));
            assertFlags(first, true, true, true, true, true);
            assertEquals("9", report(true).get(Host.HOST_VDDK_VERSION));

            Files.delete(library);
            Map<String, String> removed = report(true);
            assertFalse(removed.containsKey(Host.HOST_VDDK_LIB_DIR));
            assertFalse(removed.containsKey(Host.HOST_VDDK_VERSION));
            assertFlags(removed, false, false, false, false, false);
            verify(host, Mockito.times(2)).runNbdkitVddkDumpPlugin(root);
        }
    }

    @Test
    public void failedLoadClearsVersionButKeepsValidInstallationPath() throws IOException {
        String root = installation("libvixDiskLib.so.8");
        host.configureVddkLibDir(root);
        doReturn("vddk_library_version=8", "vddk 1.24.0\nvddk_default_libdir=/usr/lib64", "vddk_library_version=9").when(host).runNbdkitVddkDumpPlugin(root);
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            assertEquals("8", report(true).get(Host.HOST_VDDK_VERSION));
            Map<String, String> details = report(true);
            assertEquals(root, details.get(Host.HOST_VDDK_LIB_DIR));
            assertFalse(details.containsKey(Host.HOST_VDDK_VERSION));
            assertFlags(details, false, false, false, false, false);
            assertEquals("9", report(true).get(Host.HOST_VDDK_VERSION));
        }
    }

    @Test
    public void directImportDoesNotRequireCbtTools() throws IOException {
        String root = installation("libvixDiskLib.so.8");
        host.configureVddkLibDir(root);
        doReturn("vddk_library_version=8").when(host).runNbdkitVddkDumpPlugin(root);
        doReturn(true).when(host).hostSupportsInstanceConversion();
        try (MockedStatic<Script> scripts = Mockito.mockStatic(Script.class)) {
            Map<String, String> noConversion = report(false);
            assertEquals("8", noConversion.get(Host.HOST_VDDK_VERSION));
            assertFlags(noConversion, false, false, false, false, false);

            doReturn(false).when(host).hostSupportsVirtV2vInPlace();
            assertFlags(report(true), true, true, false, false, false);
            doReturn(true).when(host).hostSupportsVirtV2vInPlace();
            doReturn(false).when(host).hostSupportsQemuRbd();
            assertFlags(report(true), true, true, true, false, false);
            doReturn(true).when(host).hostSupportsQemuRbd();
            scripts.when(() -> Script.runSimpleBashScriptForExitValue(LibvirtComputingResource.QEMU_IO_SUPPORTED_CHECK_CMD)).thenReturn(1);
            assertFlags(report(true), true, false, false, false, true);
            assertFalse(host.hostSupportsVddkBlockCopy(null));
            assertTrue(host.hostSupportsVddkRbdDirectImport(null));
        }
    }

    @Test
    public void requestOverrideHasPriorityAndNeverChangesHostReporting() throws IOException {
        String root = installation("libvixDiskLib.so.8");
        String override = installation("libvixDiskLib.so.9");
        doReturn(true).when(host).hostSupportsInstanceConversion();
        doReturn("vddk_library_version=8").when(host).runNbdkitVddkDumpPlugin(root);
        doReturn("vddk_library_version=9").when(host).runNbdkitVddkDumpPlugin(override);
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class)) {
            host.configureVddkLibDir(root);
            Path invalid = folder.newFolder().toPath();
            Files.createFile(Files.createDirectory(invalid.resolve("lib64")).resolve("libvixDiskLib.so.8"));
            assertFalse(host.hostSupportsVddk(invalid.toString()));
            verify(host, never()).runNbdkitVddkDumpPlugin(Mockito.any());
            assertTrue(host.hostSupportsVddk("  "));
            assertTrue(host.hostSupportsVddkBlockCopy(override));
            verify(host).runNbdkitVddkDumpPlugin(override);
            assertEquals("8", report(true).get(Host.HOST_VDDK_VERSION));
            host.configureVddkLibDir(null);
            assertTrue(host.hostSupportsVddk(override));
            assertNull(host.getVddkLibDir());
            assertFlags(report(true), false, false, false, false, false);
        }
    }

    @Test
    public void readyExplicitlyClearsBothFieldsWhenSettingIsRemoved() throws IOException {
        String root = installation("libvixDiskLib.so.8");
        host.configureVddkLibDir(root);
        doReturn("vddk_library_version=8").when(host).runNbdkitVddkDumpPlugin(root);
        doReturn(true).when(host).isUbuntuOrDebianHost();
        doReturn(true).when(host).hostSupportsInstanceConversion();
        doReturn(false).when(host).hostSupportsOvfExport();
        doReturn(false).when(host).hostSupportsVlanFiltering();
        doReturn(false).when(host).isGuestBridgeStpEnabled();
        doReturn("").when(host).getHostVirtV2vVersion();
        doReturn("").when(host).getHostVirtV2vInPlaceVersion();
        doReturn("").when(host).getQemuImgVersion();
        doReturn("").when(host).getQemuNbdVersion();
        doReturn("").when(host).getQemuIoVersion();
        try (MockedStatic<Script> ignored = Mockito.mockStatic(Script.class);
                MockedStatic<AgentPropertiesFileHandler> props = Mockito.mockStatic(AgentPropertiesFileHandler.class)) {
            props.when(() -> AgentPropertiesFileHandler.getPropertyValue(AgentProperties.AGENT_SCRIPT_TIMEOUT)).thenReturn(30);
            LibvirtReadyCommandWrapper wrapper = new LibvirtReadyCommandWrapper();
            ReadyAnswer before = (ReadyAnswer) wrapper.execute(new ReadyCommand(1L), host);
            assertFlags(before.getDetailsMap(), true, true, true, true, true);
            assertEquals("8", before.getDetailsMap().get(Host.HOST_VDDK_VERSION));

            Path link = Path.of(root, "lib64", "libvixDiskLib.so");
            Files.delete(link);
            ReadyAnswer missing = (ReadyAnswer) wrapper.execute(new ReadyCommand(1L), host);
            assertEquals("", missing.getDetailsMap().get(Host.HOST_VDDK_LIB_DIR));
            assertEquals("", missing.getDetailsMap().get(Host.HOST_VDDK_VERSION));
            assertFlags(missing.getDetailsMap(), false, false, false, false, false);
            Files.createSymbolicLink(link, Path.of("libvixDiskLib.so.8"));
            ReadyAnswer restored = (ReadyAnswer) wrapper.execute(new ReadyCommand(1L), host);
            assertEquals("8", restored.getDetailsMap().get(Host.HOST_VDDK_VERSION));
            assertFlags(restored.getDetailsMap(), true, true, true, true, true);

            host.configureVddkLibDir(null);
            ReadyAnswer after = (ReadyAnswer) wrapper.execute(new ReadyCommand(1L), host);
            assertTrue(after.getResult());
            assertEquals("", after.getDetailsMap().get(Host.HOST_VDDK_LIB_DIR));
            assertEquals("", after.getDetailsMap().get(Host.HOST_VDDK_VERSION));
            assertFlags(after.getDetailsMap(), false, false, false, false, false);
            verify(host, Mockito.times(2)).runNbdkitVddkDumpPlugin(root);
        }
    }

    @Test
    public void failedOrTimedOutPluginCannotSupplyAVersion() throws Exception {
        Process process = Mockito.mock(Process.class);
        Mockito.when(process.waitFor(10, TimeUnit.SECONDS)).thenReturn(true, false);
        Mockito.when(process.exitValue()).thenReturn(1);
        Mockito.when(process.getInputStream()).thenReturn(new ByteArrayInputStream("vddk_library_version=8\n".getBytes(StandardCharsets.UTF_8)));
        try (MockedConstruction<ProcessBuilder> ignored = Mockito.mockConstruction(ProcessBuilder.class,
                (builder, context) -> Mockito.when(builder.start()).thenReturn(process))) {
            assertNull(host.runNbdkitVddkDumpPlugin("/opt/vddk"));
            assertNull(host.runNbdkitVddkDumpPlugin("/opt/vddk"));
            verify(process).destroyForcibly();
        }
    }
}
