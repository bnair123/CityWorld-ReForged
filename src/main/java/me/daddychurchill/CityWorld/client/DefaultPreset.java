package me.daddychurchill.CityWorld.client;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

import me.daddychurchill.CityWorld.CityWorldMod;

import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * The player's default preset ({@link CityWorldPresets#defaultPreset}): picked once on the Presets page, then every
 * time the create-world screen's World Type <em>becomes</em> CityWorld's city type, the preset's style, realms and
 * settings are put in its place, as if Customize had been opened and the preset loaded. Only on that change, not on
 * every screen init or ui-state change: init re-runs on each return from Customize, and the settings the player
 * edits there must survive. A pack's {@code lockCustomize} wins: then nothing is applied.
 */
public final class DefaultPreset {

    private DefaultPreset() {}

    /** Per ui state, whether its world type was CityWorld's city type at the last look. */
    private static final Map<WorldCreationUiState, Boolean> WAS_CITY = Collections.synchronizedMap(new WeakHashMap<>());

    public static void register() {
        NeoForge.EVENT_BUS.addListener(DefaultPreset::onInit);
    }

    private static void onInit(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof CreateWorldScreen screen))
            return;
        WorldCreationUiState state = screen.getUiState();
        if (WAS_CITY.containsKey(state))
            return;
        WAS_CITY.put(state, false);
        state.addListener(DefaultPreset::changed);
        changed(state);
    }

    private static void changed(WorldCreationUiState state) {
        boolean city = isCity(state.getWorldType().preset());
        Boolean was = WAS_CITY.put(state, city);
        if (!city || Boolean.TRUE.equals(was) || CityWorldPackConfig.lockCustomize())
            return;
        Optional<CityWorldPresets.Preset> preset = CityWorldPresets.defaultPreset();
        if (preset.isEmpty())
            return;
        CityWorldMod.LOGGER.info("CityWorld: new world starts from the default preset \"{}\" ({})",
                preset.get().name(), preset.get().file().getFileName());
        state.updateDimensions(CityWorldClient.configurator(preset.get().result()));
    }

    private static boolean isCity(Holder<WorldPreset> preset) {
        return preset != null && preset.is(CityWorldClient.CITY);
    }
}
