package io.github.aetherpx.hypertorch.hook;

import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class FlashlightTargetsTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final List<String> messages = new ArrayList<>();

    private String apk(String entry, String... sources) throws Exception {
        Path dir = temporary.newFolder().toPath();
        for (int i = 0; i < sources.length; i++) Files.writeString(dir.resolve(i + ".smali"), sources[i]);
        var options = new SmaliOptions();
        options.jobs = 1;
        Path dex = temporary.newFile().toPath();
        options.outputDexFile = dex.toString();
        assertTrue(Smali.assemble(options, dir.toString()));
        Path apk = temporary.newFile().toPath();
        try (var zip = new ZipOutputStream(Files.newOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry(entry));
            Files.copy(dex, zip);
        }
        return apk.toString();
    }

    private FlashlightTargets.Panel panel(String... paths) throws Exception {
        return new FlashlightTargets(new TorchDex(List.of(paths)), messages::add).panel();
    }

    private static String receiver(String owner, String operation) {
        return """
                .class public %1$s
                .super Landroid/content/BroadcastReceiver;
                .method public onReceive(Landroid/content/Context;Landroid/content/Intent;)V
                    .locals 0
                    invoke-direct {p0, p1, p2}, %1$s->%2$s(Landroid/content/Context;Landroid/content/Intent;)V
                    return-void
                .end method
                .method private %2$s(Landroid/content/Context;Landroid/content/Intent;)V
                    .locals 4
                    const-string v0, "miui_flashlight_camera_id"
                    invoke-virtual {p2, v0}, Landroid/content/Intent;->getStringExtra(Ljava/lang/String;)Ljava/lang/String;
                    move-result-object v1
                    const/4 v2, 0
                    const-string v0, "miui_flashlight_strength"
                    invoke-virtual {p2, v0, v2}, Landroid/content/Intent;->getIntExtra(Ljava/lang/String;I)I
                    move-result v2
                    const-string v0, "miui_flashlight_is_can_use_strength_level"
                    const/4 v3, 0
                    invoke-virtual {p2, v0, v3}, Landroid/content/Intent;->getBooleanExtra(Ljava/lang/String;Z)Z
                    move-result v3
                    const-string v0, "camera"
                    invoke-virtual {p1, v0}, Landroid/content/Context;->getSystemService(Ljava/lang/String;)Ljava/lang/Object;
                    move-result-object v0
                    check-cast v0, Landroid/hardware/camera2/CameraManager;
                    invoke-virtual {v0, v1, v3}, Landroid/hardware/camera2/CameraManager;->setTorchMode(Ljava/lang/String;Z)V
                    invoke-virtual {v0, v1, v2}, Landroid/hardware/camera2/CameraManager;->turnOnTorchWithStrengthLevel(Ljava/lang/String;I)V
                    return-void
                .end method
                """.formatted(owner, operation);
    }

    @Test public void renamedCommandWinsOverOldNameAndSameSignatureWrappers() throws Exception {
        String real = receiver("Lother/A;", "b");
        String decoy = receiver("Lmiui/systemui/flashlight/MiFlashlightOnSystemUiReceiver;", "operateCamera")
                .replace("miui_flashlight_camera_id", "another_camera_id");
        String unused = receiver("Lother/Unused;", "c").replace("invoke-direct {p0, p1, p2}, Lother/Unused;->c(Landroid/content/Context;Landroid/content/Intent;)V", "nop");
        var match = panel(apk("classes2.dex", real, decoy, unused), apk("assets/sample.dex", real)).receiver();
        assertEquals("Lother/A;", match.method().getDefiningClass());
        assertEquals("b", match.method().getName());
        assertEquals(List.of("onReceive"), match.callers().stream().map(m -> m.getName()).toList());
    }

    @Test public void conflictingCandidateInSplitIsNotSelectedByApkOrder() throws Exception {
        String base = apk("classes.dex", receiver("Lone/A;", "a"));
        String split = apk("classes.dex", receiver("Ltwo/B;", "b"));
        assertNull(panel(base, split).receiver());
        assertNull(panel(split, base).receiver());
        assertTrue(messages.contains("flashlight command: 2 matches; skipping"));
    }

    @Test public void cameraDispatchCanMoveIntoACalledReceiverHelper() throws Exception {
        String command = receiver("Lother/A;", "b");
        String helperCall = "invoke-static {v0, v1, v2, v3}, Lother/A;->c(Landroid/hardware/camera2/CameraManager;Ljava/lang/String;IZ)V";
        int first = command.indexOf("invoke-virtual {v0, v1, v3}");
        int end = command.indexOf("return-void", first);
        String extracted = command.substring(0, first) + helperCall + "\n    " + command.substring(end) + """
                .method private static c(Landroid/hardware/camera2/CameraManager;Ljava/lang/String;IZ)V
                    .locals 0
                    invoke-virtual {p0, p1, p3}, Landroid/hardware/camera2/CameraManager;->setTorchMode(Ljava/lang/String;Z)V
                    invoke-virtual {p0, p1, p2}, Landroid/hardware/camera2/CameraManager;->turnOnTorchWithStrengthLevel(Ljava/lang/String;I)V
                    return-void
                .end method
                """;
        var target = panel(apk("classes.dex", extracted)).receiver();
        assertEquals("b", target.method().getName());
        assertNull(panel(apk("classes.dex", extracted.replace(helperCall, "nop"))).receiver());
    }

    @Test public void onlyClickThatActuallyPassesHalfCanSuppressTheSavedLevel() throws Exception {
        String manager = """
                .class public Lp/M;
                .super Ljava/lang/Object;
                .field c:Landroid/content/Context;
                .method public a()F
                    .locals 3
                    iget-object v0, p0, Lp/M;->c:Landroid/content/Context;
                    invoke-virtual {v0}, Landroid/content/Context;->getContentResolver()Landroid/content/ContentResolver;
                    move-result-object v0
                    const-string v1, "mi_flashlight_strength"
                    const/high16 v2, 0x3f800000
                    invoke-static {v0, v1, v2}, Landroid/provider/Settings$Global;->getFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)F
                    move-result v2
                    return v2
                .end method
                .method public b(F)V
                    .locals 2
                    iget-object v0, p0, Lp/M;->c:Landroid/content/Context;
                    invoke-virtual {v0}, Landroid/content/Context;->getContentResolver()Landroid/content/ContentResolver;
                    move-result-object v0
                    const-string v1, "mi_flashlight_strength"
                    invoke-static {v0, v1, p1}, Landroid/provider/Settings$Global;->putFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)Z
                    return-void
                .end method
                """;
        String controller = """
                .class public Lp/C;
                .super Ljava/lang/Object;
                .implements Landroid/view/View$OnClickListener;
                .field m:Lp/M;
                .method public onClick(Landroid/view/View;)V
                    .locals 0
                    invoke-direct {p0, p1}, Lp/C;->press(Landroid/view/View;)V
                    return-void
                .end method
                """;
        String write = """
                .method private press(Landroid/view/View;)V
                    .locals 3
                    iget-object v0, p0, Lp/C;->m:Lp/M;
                    const/high16 v2, 0x3f800000
                    const/high16 v1, 0x3f000000
                    invoke-virtual {v0, v1}, Lp/M;->b(F)V
                    return-void
                .end method
                """;
        String slide = write.replace("press(", "slide(");
        var button = panel(apk("classes.dex", manager, controller + write + slide)).button();
        assertEquals("press", button.click().method().getName());
        assertEquals("b", button.save().getName());
        // The compiler copied 50% into a different register, then reused the original register.
        String copied = write.replace("invoke-virtual {v0, v1}",
                "move/from16 v2, v1\n    const/4 v1, 0\n    nop\n    invoke-virtual {v0, v2}");
        assertEquals("press", panel(apk("classes.dex", manager, controller + copied + slide)).button().click().method().getName());
        // The click now saves 100%; the unused 50% constant and a separate slider write are both decoys.
        String full = write.replace("invoke-virtual {v0, v1}", "invoke-virtual {v0, v2}");
        assertNull(panel(apk("classes.dex", manager, controller + full + slide)).button());
    }

    private FlashlightTargets.Host hostWithReset(String brightness) throws Exception {
        String source = """
                .class public Lp/T;
                .super Ljava/lang/Object;
                .implements Ljava/lang/Runnable;
                .field resolver:Landroid/content/ContentResolver;
                .field camera:Landroid/hardware/camera2/CameraManager;
                .method public run()V
                    .locals 3
                    invoke-direct {p0}, Lp/T;->reset()V
                    iget-object v0, p0, Lp/T;->resolver:Landroid/content/ContentResolver;
                    const-string v1, "mi_flashlight_strength"
                    invoke-static {v0, v1}, Landroid/provider/Settings$Global;->getFloat(Landroid/content/ContentResolver;Ljava/lang/String;)F
                    move-result v2
                    float-to-int v2, v2
                    iget-object v0, p0, Lp/T;->camera:Landroid/hardware/camera2/CameraManager;
                    const-string v1, "0"
                    invoke-virtual {v0, v1, v2}, Landroid/hardware/camera2/CameraManager;->turnOnTorchWithStrengthLevel(Ljava/lang/String;I)V
                    const/4 v2, 0
                    invoke-virtual {v0, v1, v2}, Landroid/hardware/camera2/CameraManager;->setTorchMode(Ljava/lang/String;Z)V
                    return-void
                .end method
                .method private reset()V
                    .locals 5
                    const-string v3, "ro.miui.support.superflash"
                    const/4 v4, 0
                    invoke-static {v3, v4}, Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I
                    move-result v3
                    iget-object v0, p0, Lp/T;->resolver:Landroid/content/ContentResolver;
                    const-string v4, "mi_flashlight_strength"
                    move-object/from16 v1, v4
                    %s
                    invoke-static/range {v0 .. v2}, Landroid/provider/Settings$Global;->putFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)Z
                    return-void
                .end method
                """.formatted(brightness);
        return new FlashlightTargets(new TorchDex(List.of(apk("classes.dex", source))), messages::add).host();
    }

    @Test public void tileResetRequiresTheRightKeyAndValueOnEveryIncomingPath() throws Exception {
        String branches = """
                if-eqz v3, :other
                const/high16 v4, 0x3f000000
                move/16 v2, v4
                goto :save
                :other
                const v2, 0x3f000000
                :save
                """;
        var matched = hostWithReset(branches);
        assertEquals("run", matched.tile().getName());
        assertEquals("reset", matched.reset().getName());
        assertNull(hostWithReset(branches.replace("const v2, 0x3f000000", "const v2, 0x3f800000")).reset());
        assertNull(hostWithReset(branches + "const-string v1, \"another_setting\"").reset());
        assertNull(hostWithReset(branches + "iput-object v0, p0, Lp/T;->resolver:Landroid/content/ContentResolver;").reset());
    }

    @Test public void switchCasesMustAgreeWithTheDefaultValue() throws Exception {
        String cases = """
                packed-switch v3, :cases
                const/high16 v2, 0x3f000000
                goto :save
                :selected
                const v2, 0x3f000000
                goto :save
                :cases
                .packed-switch 0x1
                    :selected
                .end packed-switch
                :save
                """;
        assertNotNull(hostWithReset(cases).reset());
        assertNull(hostWithReset(cases.replace("const v2, 0x3f000000", "const v2, 0x3f800000")).reset());
    }

    @Test public void loopAndExceptionPathsCannotCarryAStaleHalf() throws Exception {
        String loop = """
                const/high16 v2, 0x3f000000
                :head
                if-eqz v3, :save
                const/high16 v2, 0x3f800000
                const/4 v3, 0
                goto :head
                :save
                """;
        assertNull(hostWithReset(loop).reset());
        String handler = """
                const/high16 v2, 0x3f800000
                :try_start
                const-string v4, "tag"
                invoke-static {v4, v4}, Landroid/util/Log;->d(Ljava/lang/String;Ljava/lang/String;)I
                :try_end
                const/high16 v2, 0x3f000000
                goto :save
                .catch Ljava/lang/RuntimeException; {:try_start .. :try_end} :caught
                :caught
                move-exception v4
                :save
                """;
        assertNull(hostWithReset(handler).reset());
        assertNotNull(hostWithReset(handler.replace("0x3f800000", "0x3f000000")).reset());
    }
}
