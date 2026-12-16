package world.bentobox.greenhouses.listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Levelled;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import world.bentobox.greenhouses.CommonTestSetup;
import world.bentobox.greenhouses.Greenhouses;
import world.bentobox.greenhouses.Settings;
import world.bentobox.greenhouses.data.Greenhouse;
import world.bentobox.greenhouses.greenhouse.BiomeRecipe;

/**
 * Tests water freezing in {@link SnowTracker}.
 */
class SnowTrackerTest extends CommonTestSetup {

    @Mock
    private Greenhouses addon;
    @Mock
    private Settings settings;
    @Mock
    private Greenhouse gh;
    @Mock
    private BiomeRecipe recipe;

    private SnowTracker tracker;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        when(addon.getActiveWorlds()).thenReturn(List.of());
        when(addon.getSettings()).thenReturn(settings);
        when(settings.getSnowDensity()).thenReturn(1D);
        when(gh.getBiomeRecipe()).thenReturn(recipe);
        when(gh.getArea()).thenReturn(20);
        when(gh.getStillWaterBlocks()).thenReturn(16);
        when(gh.getWaterBlocks()).thenReturn(20);
        tracker = new SnowTracker(addon);
    }

    private List<Block> surface(int count, int level) {
        List<Block> blocks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Block b = mock(Block.class);
            Levelled data = mock(Levelled.class);
            when(data.getLevel()).thenReturn(level);
            when(b.getBlockData()).thenReturn(data);
            blocks.add(b);
        }
        return blocks;
    }

    private long frozen(List<Block> blocks) {
        return blocks.stream().filter(b -> mockingDetails(b).getInvocations().stream()
                .anyMatch(i -> i.getMethod().getName().equals("setType") && i.getArgument(0) == Material.ICE)).count();
    }

    @Test
    void testOnlySurplusFreezes() {
        // 50% of 20 = 10 still water needed, 16 there, so 6 can freeze
        when(recipe.getWaterCoverage()).thenReturn(50);
        List<Block> blocks = surface(10, 0);
        assertTrue(tracker.freezeWater(gh, blocks));
        assertEquals(6, frozen(blocks));
        verify(gh).setStillWaterBlocks(10);
        verify(gh).setWaterBlocks(14);
    }

    @Test
    void testNoSurplusNothingFreezes() {
        // 80% of 20 = 16 still water needed, exactly what is there
        when(recipe.getWaterCoverage()).thenReturn(80);
        List<Block> blocks = surface(10, 0);
        assertFalse(tracker.freezeWater(gh, blocks));
        assertEquals(0, frozen(blocks));
        verify(gh, never()).setStillWaterBlocks(anyInt());
    }

    @Test
    void testFlowingWaterDoesNotFreeze() {
        when(recipe.getWaterCoverage()).thenReturn(10);
        List<Block> blocks = surface(3, 4);
        assertFalse(tracker.freezeWater(gh, blocks));
        assertEquals(0, frozen(blocks));
    }

    @Test
    void testDiceSayNo() {
        when(settings.getSnowDensity()).thenReturn(0D);
        when(recipe.getWaterCoverage()).thenReturn(10);
        List<Block> blocks = surface(3, 0);
        assertFalse(tracker.freezeWater(gh, blocks));
        assertEquals(0, frozen(blocks));
    }

    @Test
    void testNotMeasuredYet() {
        when(gh.getStillWaterBlocks()).thenReturn(null);
        when(recipe.getWaterCoverage()).thenReturn(10);
        List<Block> blocks = surface(3, 0);
        assertFalse(tracker.freezeWater(gh, blocks));
        assertEquals(0, frozen(blocks));
    }

    @Test
    void testNoWaterHit() {
        assertFalse(tracker.freezeWater(gh, new ArrayList<>()));
        verify(gh, never()).getBiomeRecipe();
    }
}
