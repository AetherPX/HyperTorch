package io.github.aetherpx.hyperostorch;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TorchSettingsTest {
    @Test
    public void defaultRangeClampsOnlyPositiveLevels() {
        TorchSettings settings = TorchSettings.DEFAULTS;
        assertEquals(0, settings.brightness(0));
        assertEquals(13, settings.brightness(1));
        assertEquals(13, settings.brightness(10));
        assertEquals(65, settings.brightness(50));
        assertEquals(130, settings.brightness(100));
    }

    @Test
    public void restoredLevelUsesTheSameQuantizationAsTheSlider() {
        float saved = 0.53f;
        int sliderLevel = (int) (saved * TorchSettings.LOGICAL_MAX);
        int restoredLevel = TorchSettings.rememberedLevel(saved);
        assertEquals(sliderLevel, restoredLevel);
        assertEquals(TorchSettings.DEFAULTS.brightness(sliderLevel),
                TorchSettings.DEFAULTS.brightness(restoredLevel));
        assertEquals(1, TorchSettings.rememberedLevel(0f));
        assertEquals(100, TorchSettings.rememberedLevel(Float.NaN));
    }

    @Test
    public void customRangeDoesNotOverflowWhenScaling() {
        TorchSettings settings = new TorchSettings(50, Integer.MAX_VALUE, TorchSettings.DEFAULTS.node());
        assertEquals(1_073_741_823, settings.brightness(50));
        assertEquals(Integer.MAX_VALUE, settings.brightness(100));
        assertEquals(50, new TorchSettings(50, 50, settings.node()).brightness(1));
    }

    @Test
    public void acceptsOnlyAbsoluteSysfsNodePaths() {
        assertTrue(TorchSettings.isNodePath(TorchSettings.DEFAULTS.node()));
        assertFalse(TorchSettings.isNodePath("/sys/class/../../data/brightness"));
        assertFalse(TorchSettings.isNodePath("/sys/class//brightness"));
        assertFalse(TorchSettings.isNodePath("/sys/class/brightness\n"));
        assertFalse(TorchSettings.isNodePath("/sys"));
        assertFalse(TorchSettings.isNodePath("/sys/class/leds/"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsAnInvertedRange() {
        new TorchSettings(100, 1, TorchSettings.DEFAULTS.node());
    }
}
