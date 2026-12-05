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
}
