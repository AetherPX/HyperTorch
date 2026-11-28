package io.github.aetherpx.hyperostorch.hook;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class QtiTorchChannelTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private Path node;
    private Path trigger;
    private final List<String> writes = new ArrayList<>();

    @Before public void createLed() throws Exception {
        Path device = temporary.newFolder("device").toPath();
        Path led = Files.createDirectories(device.resolve("leds/led:torch_0"));
        Files.createSymbolicLink(led.resolve("device"), device);
        Files.createSymbolicLink(device.resolve("driver"), temporary.newFolder("leds-qti-flash").toPath());
        node = Files.writeString(led.resolve("brightness"), "0\n");
        trigger = Files.writeString(led.resolve("trigger"), "none [camera-torch0] timer\n");
    }

    private final QtiTorchChannel.Write write = (file, value) -> {
        writes.add(file.getFileName() + "=" + value);
        Files.writeString(file, value);
    };

    @Test public void onlyStagesBrightnessOnTheGatedDriver() throws Exception {
        assertTrue(QtiTorchChannel.matches(node));
        assertFalse(QtiTorchChannel.matches(trigger));
        assertFalse(QtiTorchChannel.matches(node.getParent().resolveSibling("led:switch_0").resolve("brightness")));
        Path driverLink = node.getParent().resolve("device/driver");
        Files.delete(driverLink);
        Files.writeString(driverLink.resolveSibling("uevent"), "DRIVER=leds-qti-flash\n");
        assertTrue(QtiTorchChannel.matches(node));
        Files.createSymbolicLink(driverLink, temporary.newFolder("gpio-leds").toPath());
        assertFalse(QtiTorchChannel.matches(node));
    }

    @Test public void stagesAgainEvenIfOffLeftTheSameCachedCurrent() throws Exception {
        QtiTorchChannel.stage(node, 48, write);
        // QTI switch_disable clears fnode.configured without necessarily changing LED-class readback.
        assertEquals("48", Files.readString(node));
        Files.delete(trigger); // Preparing a positive cached current needs no access to trigger.
        QtiTorchChannel.stage(node, 48, write);
        assertEquals(List.of("brightness=48", "brightness=48"), writes);
    }

    @Test public void failedOnResetsIdleChannelWithoutDetachingItsCameraTrigger() throws Exception {
        QtiTorchChannel.Setting staged = QtiTorchChannel.stage(node, 65, write);
        staged.restore(write);
        assertEquals(List.of("brightness=65", "trigger=camera-torch0"), writes);
    }

    @Test public void failedOnRestoresAnUnboundChannelButLeavesNewerChangesAlone() throws Exception {
        Files.writeString(trigger, "[none] camera-torch0 timer\n");
        QtiTorchChannel.Setting staged = QtiTorchChannel.stage(node, 65, write);
        staged.restore(write);
        assertEquals(List.of("brightness=65", "brightness=0"), writes);
        staged = QtiTorchChannel.stage(node, 48, write);
        Files.writeString(node, "13");
        staged.restore(write);
        assertEquals("13", Files.readString(node));
        Files.writeString(node, "48");
        Files.writeString(trigger, "none [timer] camera-torch0\n");
        staged.restore(write);
        assertEquals("48", Files.readString(node));
    }
}
