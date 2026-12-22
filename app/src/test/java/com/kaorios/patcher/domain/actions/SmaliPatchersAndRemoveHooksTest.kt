package com.kaorios.patcher.domain.actions

import com.kaorios.patcher.domain.actions.scripts.DisableSecureFlagScript
import com.kaorios.patcher.domain.actions.scripts.HideDevOptionsScript
import com.kaorios.patcher.domain.actions.scripts.RemoveHooksScript
import com.kaorios.patcher.domain.actions.smali.AccessibilityManagerServicePatch
import com.kaorios.patcher.domain.actions.smali.AppPkgManagerPatch
import com.kaorios.patcher.domain.actions.smali.AppsFilterBasePatch
import com.kaorios.patcher.domain.actions.smali.ComputerEnginePatch
import com.kaorios.patcher.domain.actions.smali.ContentProviderTransportPatch
import com.kaorios.patcher.domain.actions.smali.InstallerSourcePatch
import com.kaorios.patcher.domain.actions.smali.InstrumentationPatch
import com.kaorios.patcher.domain.actions.smali.KeyStore2Patch
import com.kaorios.patcher.domain.actions.smali.KeyStoreSecurityLevelPatch
import com.kaorios.patcher.domain.actions.smali.KeystorePatch
import com.kaorios.patcher.domain.actions.smali.NameValueCachePatch
import com.kaorios.patcher.domain.actions.smali.SmaliOps
import com.kaorios.patcher.domain.actions.smali.SystemServerPatch
import com.kaorios.patcher.domain.actions.smali.TargetPatcher
import com.kaorios.patcher.domain.actions.smali.TargetStatus
import com.kaorios.patcher.domain.actions.smali.TreeVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmaliPatchersAndRemoveHooksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun toMutable(smali: String): SmaliEngine.MutableMethod {
        val lines = smali.trimIndent().lines()
        return SmaliEngine.MutableMethod(lines.first(), lines.drop(1).dropLast(1).toMutableList())
    }

    private fun expectThrows(block: () -> Unit): Throwable {
        try {
            block()
        } catch (t: Throwable) {
            return t
        }
        fail("Expected an exception to be thrown")
        throw AssertionError("unreachable")
    }

    @Test
    fun rangeBoundaryCrossingDetectionAndComputerEngineRedirect() {
        val crossingV = "    invoke-static/range {v3 .. v5}, Landroid/example/X;->f(III)V\n"
        val crossingP = "    invoke-static/range {v3 .. p0}, Landroid/example/X;->f(III)V\n"
        val localsOnly = "    invoke-static/range {v0 .. v4}, Landroid/example/X;->f(IIIII)V\n"
        val paramsOnly = "    invoke-static/range {v5 .. v7}, Landroid/example/X;->f(III)V\n"

        assertTrue(SmaliOps.hasRangeCrossingBoundary(crossingV, 5))
        assertTrue(SmaliOps.hasRangeCrossingBoundary(crossingP, 5))
        assertFalse(SmaliOps.hasRangeCrossingBoundary(localsOnly, 5))
        assertFalse(SmaliOps.hasRangeCrossingBoundary(paramsOnly, 5))

        val crossed = expectThrows {
            SmaliOps.canonicalizeParamAliases(crossingV, registers = 7, paramCount = 2)
        }
        assertTrue(crossed is IllegalStateException)

        val crossedAtBase = expectThrows {
            SmaliOps.canonicalizeParamAliasesAtBase(crossingP, base = 5, width = 2)
        }
        assertTrue(crossedAtBase is IllegalStateException)

        // Even with total registers <= 15, /range crossing local/param boundary must redirect to highHook.
        val ceSmali = """
            .class public final Lcom/android/server/pm/ComputerEngine;
            .super Ljava/lang/Object;

            .method public shouldFilterApplication(Lcom/android/server/pm/pkg/PackageStateInternal;ILandroid/content/ComponentName;IIZZ)Z
                .registers 13
                .param p1, "ps"    # Lcom/android/server/pm/pkg/PackageStateInternal;
                    .annotation build Landroid/annotation/NonNull;
                    .end annotation
                .end param
                const/4 v4, 0x0
                invoke-static/range {v4 .. v6}, Landroid/example/Foo;->touch(Ljava/lang/Object;Ljava/lang/Object;I)V
                return v4
            .end method
        """.trimIndent() + "\n"

        val (patched, changed) = ComputerEnginePatch.patchVisibilityOnly(ceSmali)
        assertTrue(changed)
        assertTrue("Expected highHook path", patched.contains("invoke-static/range {v13 .. v15}"))
        assertTrue("Original crossing range must stay contiguous", patched.contains("invoke-static/range {v4 .. v6}"))
        assertTrue(
            "Hook must be inserted after .end param",
            patched.indexOf("move-object/16 v5, p0") > patched.indexOf(".end param")
        )
        ComputerEnginePatch.verifyVisibilityOnly(patched)
    }

    @Test
    fun lit16NarrowOpcodesAreCheckedByVerifyAndIncrement() {
        for (op in listOf("mul-int/lit16", "div-int/lit16", "rem-int/lit16")) {
            val smali = "    $op p0, p0, 0x3\n"
            SmaliOps.verifyRegisterEncoding(smali, registers = 16, paramCount = 1)
            val err = expectThrows {
                SmaliOps.verifyRegisterEncoding(smali, registers = 17, paramCount = 1)
            }
            assertTrue(err is IllegalArgumentException)

            val m = toMutable(
                """
                .method public static calc(I)I
                    .registers 16
                    $op p0, p0, 0x3
                    return p0
                .end method
                """
            )
            expectThrows { SmaliEngine.incrementRegistersAndReturnFree(m) }
            assertEquals("    .registers 16", m.body.first())
        }
    }

    @Test
    fun quoteAwareCommentStrippingAndWidePreserveSlots() {
        val (code, suffix) = SmaliOps.splitCodeAndComment("""    const-string v0, "color #ff0000 p0" # tail p1""")
        assertEquals("""    const-string v0, "color #ff0000 p0" """, code)
        assertEquals("# tail p1", suffix)

        val (escCode, escSuffix) = SmaliOps.splitCodeAndComment("""    const-string v0, "a\"#b p0" # real""")
        assertEquals("""    const-string v0, "a\"#b p0" """, escCode)
        assertEquals("# real", escSuffix)

        val body = """
            .method public foo(Ljava/lang/String;JLjava/lang/Object;)V
                .locals 1
                const-string v0, "keep p0 #p1" # comment p0
                invoke-static {p0, p1}, Landroid/example/X;->log(Ljava/lang/Object;Ljava/lang/String;)V
                return-void
        """.trimIndent() + "\n"
        val norm = SmaliOps.normalizeWithPreserved(
            body = body,
            paramTypes = listOf("obj", "obj", "wide", "wide_hi", "obj"),
            extraLocals = 1,
            preserveSlots = listOf(2, 4)
        )
        assertTrue(norm.body.contains(""""keep p0 #p1" # comment p0"""))
        assertTrue(norm.body.contains("invoke-static {v1, v2}"))
        val wideSaved = norm.saved.getValue(2)
        val objSaved = norm.saved.getValue(4)
        assertTrue("Wide preserve slot must reserve 2 slots", objSaved >= wideSaved + 2)
        assertTrue(norm.body.contains(".locals ${objSaved + 1}"))
        assertTrue(norm.body.contains("move-wide/16 v$wideSaved, p2"))
        assertTrue(norm.body.contains("move-object/16 v$objSaved, p4"))

        expectThrows {
            SmaliOps.normalizeWithPreserved(
                body = body,
                paramTypes = listOf("obj", "obj", "wide", "wide_hi", "obj"),
                extraLocals = 1,
                preserveSlots = listOf(3)
            )
        }
    }

    @Test
    fun removeHooksScriptPreservesStockBytecodeAcrossOps1To4() {
        val op1 = RemoveHooksScript.operations.first { it.key.endsWith("engineGetCertificateChain#headHook") }
        val m1 = toMutable(
            """
            .method public engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .registers 5
                .param p1, "alias"    # Ljava/lang/String;
                if-nez p1, :cond_ret
                return-object v0
                :cond_ret
                #Start KaoriosHook
                invoke-static {p1}, Landroid/security/kaorios/KaoriosHook;->noop(Ljava/lang/String;)V
                #End KaoriosHook
                invoke-static {}, Landroid/os/StrictMode;->noteDiskRead()V
                invoke-direct {p0, p1}, Landroid/security/keystore2/AndroidKeyStoreSpi;->getKeyMetadata(Ljava/lang/String;)Landroid/system/keystore2/KeyEntryResponse;
                move-result-object v0
                return-object v0
            .end method
            """
        )
        op1.transform(m1)
        val r1 = m1.render()
        assertFalse(r1.contains("#Start KaoriosHook"))
        assertTrue(r1.contains("if-nez p1, :cond_ret"))
        assertTrue(r1.contains("StrictMode;->noteDiskRead()V"))

        val op2 = RemoveHooksScript.operations.first { it.key.endsWith("engineGetCertificateChain#tailHook") }
        val m2 = toMutable(
            """
            .method public engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .registers 5
                aput-object v2, v3, v4
                invoke-static {v3}, Lcom/example/Keep;->audit([Ljava/security/cert/Certificate;)V
                invoke-static {p0, p1, v3}, Landroid/security/ntmanager/NTHooks;->CertificateChainIfNeeded(Ljava/lang/Object;Ljava/lang/String;[Ljava/security/cert/Certificate;)[Ljava/security/cert/Certificate;
                move-result-object v3
                return-object v3
            .end method
            """
        )
        op2.transform(m2)
        val r2 = m2.render()
        assertTrue("Non-hook invoke must survive Op 2", r2.contains("Lcom/example/Keep;->audit"))
        assertFalse("Known vendor hook must be removed by Op 2", r2.contains("NTHooks;->CertificateChainIfNeeded"))

        val op3 = RemoveHooksScript.operations.first { it.key.endsWith("KeyStore2.getKeyEntry#headHook") }
        val m3 = toMutable(
            """
            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .registers 4
                .annotation build Landroid/annotation/NonNull;
                .end annotation
                invoke-static {}, Landroid/os/StrictMode;->noteDiskRead()V
                invoke-static {p1}, Lcom/example/Keep;->trace(Ljava/lang/Object;)V
                invoke-static/range {p1 .. p1}, Landroid/security/kaorios/KaoriosHook;->preGetKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                move-result-object v2
                if-eqz v2, :cond_kaorios_ks2_get_stock
                return-object v2
                :cond_kaorios_ks2_get_stock
                new-instance v0, Landroid/security/KeyStore2${'$'}${'$'}ExternalSyntheticLambda0;
                return-object v0
            .end method
            """
        )
        op3.transform(m3)
        val r3 = m3.render()
        assertTrue(r3.contains("noteDiskRead()V"))
        assertTrue(r3.contains("Lcom/example/Keep;->trace"))
        assertTrue(r3.contains(".end annotation"))
        assertFalse(r3.contains("preGetKeyEntry"))

        val op4 = RemoveHooksScript.operations.first { it.key.endsWith("KeyStore2.getKeyEntry#tailHook") }
        val m4 = toMutable(
            """
            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .registers 4
                check-cast v0, Landroid/system/keystore2/KeyEntryResponse;
                :try_end_0
                .catchall {:try_start_0 .. :try_end_0} :catchall_0
                invoke-static {v0}, Lcom/example/Keep;->log(Ljava/lang/Object;)V
                #Start KaoriosHook
                invoke-static/range {v2 .. v3}, Landroid/security/kaorios/KaoriosHook;->postGetKeyEntry(Landroid/system/keystore2/KeyDescriptor;Landroid/system/keystore2/KeyEntryResponse;)Landroid/system/keystore2/KeyEntryResponse;
                move-result-object v0
                #End KaoriosHook
                return-object v0
            .end method
            """
        )
        op4.transform(m4)
        val r4 = m4.render()
        assertTrue(r4.contains(":try_end_0"))
        assertTrue(r4.contains(".catchall {:try_start_0 .. :try_end_0} :catchall_0"))
        assertTrue(r4.contains("Lcom/example/Keep;->log"))
        assertFalse(r4.contains("postGetKeyEntry"))
        assertFalse(r4.contains("#Start KaoriosHook"))
    }

    @Test
    fun keyStore2GeneratesUniqueNullLabelsAndScopesLambdaCheck() {
        val ks2 = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            # comment mentioning setSecurityLevelInt(I)V outside lambda
            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public deleteKey(Landroid/system/keystore2/KeyDescriptor;)V
                .locals 0
                return-void
            .end method

            .method private static synthetic lambda${'$'}getSecurityLevel(I)Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                if-eqz p0, :cond_alt
                return-object v0
                :cond_alt
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val (patched, changed) = KeyStore2Patch.patch(ks2)
        assertTrue(changed)
        assertTrue(patched.contains(":cond_kaorios_ksl_null"))
        assertTrue(patched.contains(":cond_kaorios_ksl_null_1"))
        val lamLabels = Regex("(?m)^[ \\t]*(:cond_kaorios_ksl_null[^\\s]*)[ \\t]*$")
            .findAll(patched).map { it.groupValues[1] }.toList()
        assertEquals(2, lamLabels.size)
        assertNotEquals(lamLabels[0], lamLabels[1])
        KeyStore2Patch.verify(patched)
    }

    @Test
    fun keyStoreSecurityLevelVerifyChecksInitAndSetterMethod() {
        val missingInit = """
            .class public Landroid/security/KeyStoreSecurityLevel;
            .super Ljava/lang/Object;

            .method public generateKey(Landroid/system/keystore2/KeyDescriptor;Landroid/system/keystore2/KeyDescriptor;Ljava/util/Collection;I[B)Landroid/system/keystore2/KeyMetadata;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"
        expectThrows { KeyStoreSecurityLevelPatch.patch(missingInit) }

        val valid = """
            .class public Landroid/security/KeyStoreSecurityLevel;
            .super Ljava/lang/Object;

            .method public constructor <init>(Landroid/system/keystore2/IKeystoreSecurityLevel;)V
                .locals 0
                invoke-direct {p0}, Ljava/lang/Object;-><init>()V
                return-void
            .end method

            .method public generateKey(Landroid/system/keystore2/KeyDescriptor;Landroid/system/keystore2/KeyDescriptor;Ljava/util/Collection;I[B)Landroid/system/keystore2/KeyMetadata;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"
        val (patched, _) = KeyStoreSecurityLevelPatch.patch(valid)
        KeyStoreSecurityLevelPatch.verify(patched)

        val brokenInit = patched.replace(
            "iput v0, v0, Landroid/security/KeyStoreSecurityLevel;->mSecurityLevelInt:I",
            "nop"
        ).replace(
            "iput v2, v0, Landroid/security/KeyStoreSecurityLevel;->mSecurityLevelInt:I",
            "nop"
        )
        expectThrows { KeyStoreSecurityLevelPatch.verify(brokenInit) }
    }

    @Test
    fun smaliEngineAnnotationNestingTightAputAndFeatureOverrideStop() {
        val m = toMutable(
            """
            .method public getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I
                .registers 5
                .param p1, "cr"    # Landroid/content/ContentResolver;
                    .annotation build Landroid/annotation/NonNull;
                        .subannotation Landroid/annotation/Flag;
                            value = "x"
                        .end subannotation
                    .end annotation
                .end param
                const/4 v0, 0x0
                return v0
            .end method
            """
        )
        SmaliEngine.insertAfterEndAnnotation(m, "const/4 v0, 0x1")
        val rendered = m.render()
        assertTrue(rendered.indexOf("#Start KaoriosHook") > rendered.indexOf(".end param"))

        // Mismatched tight const/4 index register must NOT match.
        val mismatchedBody = listOf(
            "    const/4 v0, 0x0",
            "    aput-object v2, v3, v4",
            "    return-object v1"
        )
        assertEquals(null, SmaliEngine.findEngineGetCertificateChainAputReturn(mismatchedBody))

        // removeKaoriFeatureOverridesBlock must stop strictly at #End KaoriosHook.
        val featMethod = toMutable(
            """
            .method public hasSystemFeature(Ljava/lang/String;I)Z
                .registers 4
                #Start KaoriosHook
                invoke-static {}, Landroid/app/ActivityThread;->currentPackageName()Ljava/lang/String;
                move-result-object v0
                const/4 v0, 0x1
                return v0
                #End KaoriosHook
                :cond_stock
                const/4 v0, 0x0
                return v0
            .end method
            """
        )
        SmaliEngine.removeKaoriFeatureOverridesBlock(featMethod)
        val featOut = featMethod.render()
        assertFalse(featOut.contains("#Start KaoriosHook"))
        assertFalse(featOut.contains("#End KaoriosHook"))
        assertTrue("Stock label after #End KaoriosHook must survive", featOut.contains(":cond_stock"))
    }

    @Test
    fun disableSecureFlagUsesUniqueLabelAndConst16ForHighMovedReg() {
        val m = toMutable(
            """
            .method public captureDisplay(ILandroid/window/ScreenCaptureInternal${'$'}CaptureArgs;Landroid/window/ScreenCaptureInternal${'$'}ScreenCaptureListener;)V
                .registers 21
                :cond_kaorios
                :cond_kaorios_sec
                invoke-interface/range {v0 .. v2}, Lcom/android/server/wm/WindowManagerServiceStub;->notAllowCaptureDisplay(Lcom/android/server/wm/RootWindowContainer;I)Z
                move-result v16
                return-void
            .end method
            """
        )
        assertTrue(DisableSecureFlagScript.patchCaptureDisplayMethod(m))
        val out = m.render()
        assertTrue(out.contains("const/16 v16, 0x0"))
        assertFalse(out.contains("const/4 v16, 0x0"))
        assertTrue(out.contains(":cond_kaorios_sec_"))
        assertFalse(DisableSecureFlagScript.patchCaptureDisplayMethod(m))
    }

    @Test
    fun hideDevOptionsInjectsAfterParamAnnotationsAndReturnsEmptyForA11y() {
        val stringOps = HideDevOptionsScript.operations.filter {
            it.methodSignature.endsWith(")Ljava/lang/String;") && it.fileTransform == null
        }
        assertEquals(7, stringOps.size)
        for (op in stringOps) {
            val isConfig = op.key.contains("Config")
            val m = if (isConfig) {
                toMutable(
                    """
                    .method public static getString(Ljava/lang/String;)Ljava/lang/String;
                        .registers 3
                        .param p0, "name"    # Ljava/lang/String;
                            .annotation build Landroid/annotation/NonNull;
                            .end annotation
                        .end param
                        const/4 v0, 0x0
                        return-object v0
                    .end method
                    """
                )
            } else {
                toMutable(
                    """
                    .method public static getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;
                        .registers 4
                        .param p0, "cr"    # Landroid/content/ContentResolver;
                            .annotation build Landroid/annotation/NonNull;
                            .end annotation
                        .end param
                        const/4 v0, 0x0
                        return-object v0
                    .end method
                    """
                )
            }
            op.transform(m)
            val out = m.render()
            assertTrue("${op.key} must inject after .end param", out.indexOf("#Start KaoriosHook") > out.indexOf(".end param"))
            assertTrue("${op.key} must check enabled_accessibility_services", out.contains("\"enabled_accessibility_services\""))
            assertTrue("${op.key} must return empty string for enabled_accessibility_services", out.contains("const-string p0, \"\""))
            assertTrue("${op.key} must still return \"0\" for other keys", out.contains("const-string p0, \"0\""))
        }

        val intOp = HideDevOptionsScript.operations.first {
            it.key == "framework/Settings.Global.getInt_ContentResolver_String_Int"
        }
        val intMethod = toMutable(
            """
            .method public static getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I
                .registers 5
                .param p0, "cr"    # Landroid/content/ContentResolver;
                    .annotation build Landroid/annotation/NonNull;
                    .end annotation
                .end param
                :cond_kaorios
                const/4 v0, 0x0
                return v0
            .end method
            """
        )
        intOp.transform(intMethod)
        val intOut = intMethod.render()
        assertTrue(intOut.indexOf("#Start KaoriosHook") > intOut.indexOf(".end param"))
        assertTrue(intOut.contains(":cond_kaorios_"))
    }

    @Test
    fun crlfInputsAndStrictVerifiersPassAndRejectWeakPatches() {
        val ceInstallerCrlf = (
            ".class public final Lcom/android/server/pm/ComputerEngine;\n" +
                ".super Ljava/lang/Object;\n" +
                ".method public getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;\n" +
                "    .locals 3\n" +
                "    .param p1, \"pkg\"    # Ljava/lang/String;\n" +
                "        .annotation build Lcom/p1/Anno;\n" +
                "        .end annotation\n" +
                "    .end param\n" +
                "    const-string v2, \"p0 #p1\"\n" +
                "    invoke-static {}, Landroid/os/Binder;->getCallingUid()I\n" +
                "    move-result v0\n" +
                "    invoke-virtual {p0, p1, v0}, Lcom/android/server/pm/ComputerEngine;->getInstallSource(Ljava/lang/String;I)Lcom/android/server/pm/InstallSource;\n" +
                "    move-result-object v1\n" +
                "    iget-object v1, v1, Lcom/android/server/pm/InstallSource;->mInstallerPackageName:Ljava/lang/String;\n" +
                "    return-object v1\n" +
                ".end method\n" +
                ".method public getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;\n" +
                "    .locals 7\n" +
                "    invoke-static {}, Landroid/os/Binder;->getCallingUid()I\n" +
                "    move-result v0\n" +
                "    invoke-virtual {p0, p1, v0}, Lcom/android/server/pm/ComputerEngine;->getInstallSource(Ljava/lang/String;I)Lcom/android/server/pm/InstallSource;\n" +
                "    move-result-object v1\n" +
                "    iget-object v4, v1, Lcom/android/server/pm/InstallSource;->mInstallerPackageName:Ljava/lang/String;\n" +
                "    const/4 v2, 0x0\n" +
                "    const/4 v3, 0x0\n" +
                "    const/4 v5, 0x0\n" +
                "    const/4 v6, 0x0\n" +
                "    new-instance v0, Landroid/content/pm/InstallSourceInfo;\n" +
                "    invoke-direct/range {v0 .. v5}, Landroid/content/pm/InstallSourceInfo;-><init>(Ljava/lang/String;Landroid/content/pm/SigningInfo;Ljava/lang/String;Ljava/lang/String;I)V\n" +
                "    return-object v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")

        val (instPatched, instChanged) = InstallerSourcePatch.patch(ceInstallerCrlf)
        assertTrue(instChanged)
        assertTrue(instPatched.contains("Lcom/p1/Anno;"))
        assertTrue(instPatched.contains("\"p0 #p1\""))
        InstallerSourcePatch.verify(instPatched)

        // InstrumentationPatch must ignore return-object inside comment/string.
        val instrCrlf = (
            ".class public Landroid/app/Instrumentation;\n" +
                ".super Ljava/lang/Object;\n" +
                ".method public static newApplication(Ljava/lang/Class;Landroid/content/Context;)Landroid/app/Application;\n" +
                "    .locals 1\n" +
                "    const-string v0, \"return-object v0\"\n" +
                "    # return-object v0\n" +
                "    return-object v0\n" +
                ".end method\n" +
                ".method public newApplication(Ljava/lang/ClassLoader;Ljava/lang/String;Landroid/content/Context;)Landroid/app/Application;\n" +
                "    .locals 1\n" +
                "    const/4 v0, 0x0\n" +
                "    return-object v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (instrPatched, _) = InstrumentationPatch.patch(instrCrlf)
        assertEquals(2, instrPatched.split("KaoriosHook;->initContext").size - 1)
        InstrumentationPatch.verify(instrPatched)

        // AccessibilityManagerServicePatch fails closed on 0 matched methods.
        val emptyA11y = ".class public Lcom/android/server/accessibility/AccessibilityManagerService;\r\n.super Ljava/lang/Object;\r\n"
        expectThrows { AccessibilityManagerServicePatch.patch(emptyA11y) }
        expectThrows { AccessibilityManagerServicePatch.verify(emptyA11y) }

        // AppsFilterBasePatch.verify rejects loose substring fake.
        val fakeAf = """
            .class public Lcom/android/server/pm/AppsFilterBase;
            .super Ljava/lang/Object;
            .method public shouldFilterApplication(Lcom/android/server/pm/pkg/PackageDataSnapshot;ILjava/lang/Object;Lcom/android/server/pm/pkg/PackageStateInternal;I)Z
                .locals 10
                # Landroid/security/kaorios/KaoriosHook;->shouldHidePackageForUid(ILjava/lang/String;Z)Z
                const/16 v0, 0x1
                return v0
            .end method
        """.trimIndent() + "\n"
        expectThrows { AppsFilterBasePatch.verify(fakeAf) }

        // SystemServerPatch CRLF + rejects non-dominating hook.
        val ssCrlf = (
            ".class public final Lcom/android/server/SystemServer;\n" +
                ".super Ljava/lang/Object;\n" +
                ".method private run()V\n" +
                "    .locals 0\n" +
                "    invoke-static {}, Landroid/os/Looper;->loop()V\n" +
                "    return-void\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (ssPatched, _) = SystemServerPatch.patch(ssCrlf)
        SystemServerPatch.verify(ssPatched)
        val badSs = ssPatched.replace(
            "invoke-static {}, Landroid/os/Looper;->loop()V",
            "    :cond_skip\r\n    invoke-static {}, Landroid/os/Looper;->loop()V"
        )
        expectThrows { SystemServerPatch.verify(badSs) }

        // ContentProviderTransportPatch CRLF + rejects missing register move sequence.
        val cptCrlf = (
            ".class Landroid/content/ContentProvider\$Transport;\n" +
                ".super Landroid/content/ContentProviderNative;\n" +
                ".method public call(Landroid/content/AttributionSource;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Landroid/os/Bundle;)Landroid/os/Bundle;\n" +
                "    .locals 1\n" +
                "    const/4 v0, 0x0\n" +
                "    return-object v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (cptPatched, _) = ContentProviderTransportPatch.patch(cptCrlf)
        ContentProviderTransportPatch.verify(cptPatched)
        expectThrows { ContentProviderTransportPatch.verify(cptPatched.replace("move-object/16 v7, v12", "nop")) }

        // NameValueCachePatch CRLF + rejects hook not at entry.
        val nvcCrlf = (
            ".class public Landroid/provider/Settings\$NameValueCache;\n" +
                ".super Ljava/lang/Object;\n" +
                ".method public getStringForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)Ljava/lang/String;\n" +
                "    .registers 6\n" +
                "    const/4 v0, 0x0\n" +
                "    return-object v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (nvcPatched, _) = NameValueCachePatch.patch(nvcCrlf)
        NameValueCachePatch.verify(nvcPatched)

        // TargetPatcher + TreeVerifier CRLF.
        val res = TargetPatcher.apply("SystemServer.smali", ssCrlf)
        assertEquals(res.error, TargetStatus.PATCHED, res.status)
        val root = tmp.newFolder("ss-root")
        File(root, "com/android/server/SystemServer.smali").apply {
            parentFile?.mkdirs()
            writeText(res.content)
        }
        TreeVerifier.verifySystemServer(root)

        // KeystorePatch CRLF.
        val genCrlf = (
            ".class public Landroid/security/keystore2/AndroidKeyStoreKeyPairGeneratorSpi;\n" +
                ".super Ljava/security/KeyPairGeneratorSpi;\n" +
                ".method public generateKeyPair()Ljava/security/KeyPair;\n" +
                "    .registers 2\n" +
                "    const/4 v0, 0x0\n" +
                "    return-object v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (genPatched, _) = KeystorePatch.patchGenerator(genCrlf)
        KeystorePatch.verifyGenerator(genPatched)

        // AppPkgManagerPatch CRLF + injects after .param/.annotation.
        val apmCrlf = (
            ".class public Landroid/app/ApplicationPackageManager;\n" +
                ".super Landroid/content/pm/PackageManager;\n" +
                ".method public hasSystemFeature(Ljava/lang/String;I)Z\n" +
                "    .locals 1\n" +
                "    .param p1, \"name\"    # Ljava/lang/String;\n" +
                "        .annotation build Landroid/annotation/NonNull;\n" +
                "        .end annotation\n" +
                "    .end param\n" +
                "    const/4 v0, 0x0\n" +
                "    return v0\n" +
                ".end method\n"
            ).replace("\n", "\r\n")
        val (apmPatched, _) = AppPkgManagerPatch.patch(apmCrlf)
        assertTrue(apmPatched.indexOf("KaoriosHook;->hasSystemFeature") > apmPatched.indexOf(".end param"))
        AppPkgManagerPatch.verify(apmPatched)
    }

    @Test
    fun installerSourceRejectsArgs4Aliasing() {
        val aliased = """
            .class public final Lcom/android/server/pm/ComputerEngine;
            .super Ljava/lang/Object;

            .method public getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;
                .locals 2
                invoke-static {}, Landroid/os/Binder;->getCallingUid()I
                move-result v0
                invoke-virtual {p0, p1, v0}, Lcom/android/server/pm/ComputerEngine;->getInstallSource(Ljava/lang/String;I)Lcom/android/server/pm/InstallSource;
                move-result-object v1
                iget-object v1, v1, Lcom/android/server/pm/InstallSource;->mInstallerPackageName:Ljava/lang/String;
                return-object v1
            .end method

            .method public getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;
                .locals 6
                invoke-static {}, Landroid/os/Binder;->getCallingUid()I
                move-result v0
                invoke-virtual {p0, p1, v0}, Lcom/android/server/pm/ComputerEngine;->getInstallSource(Ljava/lang/String;I)Lcom/android/server/pm/InstallSource;
                move-result-object v1
                iget-object v4, v1, Lcom/android/server/pm/InstallSource;->mInstallerPackageName:Ljava/lang/String;
                const/4 v2, 0x0
                const/4 v5, 0x0
                new-instance v0, Landroid/content/pm/InstallSourceInfo;
                invoke-direct {v0, v4, v2, v4, v4, v5}, Landroid/content/pm/InstallSourceInfo;-><init>(Ljava/lang/String;Landroid/content/pm/SigningInfo;Ljava/lang/String;Ljava/lang/String;I)V
                return-object v0
            .end method
        """.trimIndent() + "\n"
        expectThrows { InstallerSourcePatch.patch(aliased) }
    }

    @Test
    fun registerBumpsWriteBackCanonicalizedParamAliases() {
        // incrementRegistersAndReturnFree must persist v{oldLocals} -> p0 rewrite before bumping .registers.
        val incMethod = toMutable(
            """
            .method public call(Ljava/lang/Object;)V
                .registers 2
                invoke-static {v1}, Landroid/example/X;->touch(Ljava/lang/Object;)V
                return-void
            .end method
            """
        )
        val freeReg = SmaliEngine.incrementRegistersAndReturnFree(incMethod)
        assertEquals("v0", freeReg)
        val incOut = incMethod.render()
        assertTrue(incOut.contains(".registers 3"))
        assertTrue("v1 alias must be rewritten to p1", incOut.contains("invoke-static {p1}"))
        assertFalse(incOut.contains("invoke-static {v1}"))

        // ensureEntryLocals (via insertAfterEndAnnotation) on .registers must persist v{oldLocals} -> p0.
        val entryRegMethod = toMutable(
            """
            .method public static helper(Ljava/lang/Object;)V
                .registers 1
                invoke-static {v0}, Landroid/example/X;->touch(Ljava/lang/Object;)V
                return-void
            .end method
            """
        )
        SmaliEngine.insertAfterEndAnnotation(entryRegMethod, "const/4 v0, 0x0")
        val entryRegOut = entryRegMethod.render()
        assertTrue(entryRegOut.contains(".registers 2"))
        assertTrue("v0 param alias must be rewritten to p0", entryRegOut.contains("invoke-static {p0}"))

        // ensureEntryLocals on .locals must canonicalize v{oldLocals} -> p0 AND reject /range boundary crossing.
        val entryLocalsMethod = toMutable(
            """
            .method public static helperLocals(Ljava/lang/Object;)V
                .locals 0
                invoke-static {v0}, Landroid/example/X;->touch(Ljava/lang/Object;)V
                return-void
            .end method
            """
        )
        SmaliEngine.insertAfterEndAnnotation(entryLocalsMethod, "const/4 v0, 0x0")
        val entryLocalsOut = entryLocalsMethod.render()
        assertTrue(entryLocalsOut.contains(".locals 1"))
        assertTrue("v0 param alias must be rewritten to p0", entryLocalsOut.contains("invoke-static {p0}"))

        val crossingLocalsMethod = toMutable(
            """
            .method public static crossing(Ljava/lang/Object;)V
                .locals 1
                invoke-static/range {v0 .. v1}, Landroid/example/X;->both(Ljava/lang/Object;Ljava/lang/Object;)V
                return-void
            .end method
            """
        )
        expectThrows { SmaliEngine.insertAfterEndAnnotation(crossingLocalsMethod, "const/4 v1, 0x0") }
        assertTrue(crossingLocalsMethod.render().contains(".locals 1"))
    }

    @Test
    fun removeHooksScriptStripsNtManagerInstrumentationVoidInvokesAndKeepsStock() {
        val op9 = RemoveHooksScript.operations.first {
            it.key == "framework/Instrumentation.newApplication_ClassContext#ntmanager"
        }
        val m1 = toMutable(
            """
            .method public static newApplication(Ljava/lang/Class;Landroid/content/Context;)Landroid/app/Application;
                .registers 3
                invoke-static {p1}, Landroid/security/ntmanager/PifEarlyInit;->init(Landroid/content/Context;)V
                invoke-static {p1}, Landroid/security/ntmanager/NexAlloyRuntime;->initBeforeApplication(Landroid/content/Context;)V
                invoke-virtual {p0}, Ljava/lang/Class;->newInstance()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Landroid/app/Application;
                invoke-virtual {v0, p1}, Landroid/app/Application;->attach(Landroid/content/Context;)V
                invoke-static {p1}, Landroid/security/ntmanager/NTHooks;->initContext(Landroid/content/Context;)V
                invoke-static {p1}, Lcom/example/Keep;->afterAttach(Landroid/content/Context;)V
                return-object v0
            .end method
            """
        )
        op9.transform(m1)
        val r1 = m1.render()
        assertFalse(r1.contains("PifEarlyInit;->init"))
        assertFalse(r1.contains("NexAlloyRuntime;->initBeforeApplication"))
        assertFalse(r1.contains("NTHooks;->initContext"))
        assertTrue(r1.contains("Application;->attach"))
        assertTrue(r1.contains("Lcom/example/Keep;->afterAttach"))

        val op10 = RemoveHooksScript.operations.first {
            it.key == "framework/Instrumentation.newApplication_LoaderStringContext#ntmanager"
        }
        val m2 = toMutable(
            """
            .method public newApplication(Ljava/lang/ClassLoader;Ljava/lang/String;Landroid/content/Context;)Landroid/app/Application;
                .registers 5
                invoke-static/range {p3 .. p3}, Landroid/security/ntmanager/NTHooks;->initContext(Landroid/content/Context;)V
                invoke-virtual {p1, p2}, Ljava/lang/ClassLoader;->loadClass(Ljava/lang/String;)Ljava/lang/Class;
                move-result-object v0
                invoke-static {v0, p3}, Landroid/app/Instrumentation;->newApplication(Ljava/lang/Class;Landroid/content/Context;)Landroid/app/Application;
                move-result-object v0
                return-object v0
            .end method
            """
        )
        op10.transform(m2)
        val r2 = m2.render()
        assertFalse(r2.contains("NTHooks;->initContext"))
        assertTrue(r2.contains("loadClass(Ljava/lang/String;)Ljava/lang/Class;"))
        assertTrue(r2.contains("Instrumentation;->newApplication(Ljava/lang/Class;Landroid/content/Context;)"))
    }

    @Test
    fun projectRyuRemoverUnwrapsWrappersStripsVoidCallsAndGatesDeletionOnZeroRefs() {
        val spiWithRyu = """
            .class public Landroid/security/keystore2/AndroidKeyStoreSpi;
            .super Ljava/security/KeyStoreSpi;

            .method private whitelist test-api projectryu${'$'}stock${'$'}engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .locals 3
                const/4 v0, 0x0
                if-nez p1, :cond_ret
                return-object v0
                :cond_ret
                const/4 v1, 0x1
                new-array v2, v1, [Ljava/security/cert/Certificate;
                aput-object v0, v2, v0
                return-object v2
                return-object v0
            .end method

            .method public whitelist test-api engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .registers 6
                invoke-static {}, Landroid/security/ProjectRYUHook;->onCertificateChainRequested()V
                invoke-direct/range {p0 .. p1}, Landroid/security/keystore2/AndroidKeyStoreSpi;->projectryu${'$'}stock${'$'}engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                move-result-object v0
                return-object v0
            .end method

            .method public engineGetCertificate(Ljava/lang/String;)Ljava/security/cert/Certificate;
                .locals 2
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        // Direct KeystorePatch on ProjectRYU wrapper must report an actionable hint.
        val hintErr = TargetPatcher.apply("AndroidKeyStoreSpi.smali", spiWithRyu)
        assertTrue(hintErr.error.orEmpty().contains("ProjectRYU"))

        val (unwrappedSpi, spiStats) = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.unwrapTextWithStats(spiWithRyu)
        assertEquals(1, spiStats.first)
        assertFalse(unwrappedSpi.contains("projectryu\$stock\$"))
        assertFalse(unwrappedSpi.contains("ProjectRYUHook"))
        val patchedSpi = TargetPatcher.apply("AndroidKeyStoreSpi.smali", unwrappedSpi)
        assertEquals(patchedSpi.error, TargetStatus.PATCHED, patchedSpi.status)

        // Package-private methods (no modifier word) + static wrapper + void init call.
        val pkgPrivate = """
            .class public Lcom/android/server/wm/WindowState;
            .super Ljava/lang/Object;

            .method private projectryu${'$'}stock${'$'}isSecureLocked()Z
                .registers 2
                const/4 v0, 0x1
                return v0
            .end method

            .method isSecureLocked()Z
                .registers 2
                invoke-static {}, Landroid/security/ProjectRYUHook;->isSecureFlag()Z
                move-result v0
                if-eqz v0, :cond_stock
                const/4 v0, 0x0
                return v0
                :cond_stock
                invoke-direct/range {p0 .. p0}, Lcom/android/server/wm/WindowState;->projectryu${'$'}stock${'$'}isSecureLocked()Z
                move-result v0
                return v0
            .end method
        """.trimIndent() + "\n"
        val (unwrappedWs, wsStats) = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.unwrapTextWithStats(pkgPrivate)
        assertEquals(1, wsStats.first)
        assertTrue(unwrappedWs.contains(".method isSecureLocked()Z"))
        assertFalse(unwrappedWs.contains("ProjectRYUHook"))

        // Void lifecycle call removal must not disturb surrounding stock code.
        val at = """
            .class public Landroid/app/ActivityThread;
            .super Ljava/lang/Object;
            .method private handleBindApplication()V
                .locals 1
                invoke-static/range {v8 .. v8}, Landroid/security/ProjectRYUHook;->initContext(Landroid/content/Context;)V
                invoke-static {}, Landroid/app/ActivityThreadStub;->get()Landroid/app/ActivityThreadStub;
                return-void
            .end method
        """.trimIndent() + "\n"
        val (unwrappedAt, atStats) = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.unwrapTextWithStats(at)
        assertEquals(1, atStats.second)
        assertFalse(unwrappedAt.contains("ProjectRYUHook"))
        assertTrue(unwrappedAt.contains("ActivityThreadStub;->get()"))

        // Fail-closed: refuse to unwrap if another method calls projectryu$stock$.
        val externalCaller = """
            .class public Ltest/Foo;
            .super Ljava/lang/Object;
            .method private static projectryu${'$'}stock${'$'}get(Ljava/lang/String;)Ljava/lang/String;
                .locals 0
                return-object p0
            .end method
            .method public static get(Ljava/lang/String;)Ljava/lang/String;
                .locals 1
                invoke-static {p0}, Landroid/security/ProjectRYUHook;->getSpoofedProperty(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v0
                invoke-static/range {p0 .. p0}, Ltest/Foo;->projectryu${'$'}stock${'$'}get(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v0
                return-object v0
            .end method
            .method public static other(Ljava/lang/String;)Ljava/lang/String;
                .locals 1
                invoke-static/range {p0 .. p0}, Ltest/Foo;->projectryu${'$'}stock${'$'}get(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v0
                return-object v0
            .end method
        """.trimIndent() + "\n"
        val (_, extStats) = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.unwrapTextWithStats(externalCaller)
        assertEquals(0, extStats.first)

        // cleanupRoots deletes implementation classes only when 0 external refs remain.
        val ws = tmp.newFolder("ryu_ws")
        val fw = File(ws, "framework_dex_decomp").apply { mkdirs() }
        val c1 = File(fw, "classes").apply { mkdirs() }
        val c4 = File(fw, "classes4").apply { mkdirs() }
        val ryuHook = File(c4, "android/security/ProjectRYUHook.smali").apply {
            parentFile?.mkdirs(); writeText(".class public final Landroid/security/ProjectRYUHook;\n")
        }
        val ryuHelper = File(c4, "com/projectryu/ProjectRYUHelper.smali").apply {
            parentFile?.mkdirs(); writeText(".class public final Lcom/projectryu/ProjectRYUHelper;\n")
        }
        val keptCaller = File(c1, "test/Remaining.smali").apply {
            parentFile?.mkdirs()
            writeText(".class Ltest/Remaining;\n.method foo()V\n    invoke-static {}, Landroid/security/ProjectRYUHook;->unknownHook()V\n    return-void\n.end method\n")
        }
        val resKept = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.cleanupRoots(listOf(fw))
        assertEquals(0, resKept.deletedItems)
        assertTrue(ryuHook.exists() && ryuHelper.exists())
        assertEquals(1, resKept.remainingRefFiles.size)

        keptCaller.writeText(".class Ltest/Remaining;\n.method foo()V\n    return-void\n.end method\n")
        val resDeleted = com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover.cleanupRoots(listOf(fw))
        assertTrue(resDeleted.deletedItems >= 2)
        assertFalse(ryuHook.exists())
        assertFalse(ryuHelper.exists())
    }
}
