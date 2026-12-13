package world.bentobox.greenhouses.listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Levelled;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import world.bentobox.greenhouses.Greenhouses;
import world.bentobox.greenhouses.Settings;
import world.bentobox.greenhouses.data.Greenhouse;
import world.bentobox.greenhouses.greenhouse.BiomeRecipe;

/**
 * Tests water freezing in {@link SnowTracker}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SnowTrackerTest {

    @Mock
    private Greenhouses addon;
    @Mock
    private Settings settings;
    @Mock
    private Greenhouse gh;
    @Mock
    private BiomeRecipe recipe;
    @Mock
    private World world;
    @Mock
    private Location location;

    private SnowTracker tracker;

    @BeforeEach
    void setUp() {
        when(addon.getActiveWorlds()).thenReturn(List.of());
        when(addon.getSettings()).thenReturn(settings);
        when(settings.getSnowDensity()).thenReturn(1D);
        when(gh.getLocation()).thenReturn(location);
        when(location.getWorld()).thenReturn(world);
        when(gh.getBiomeRecipe()).thenReturn(recipe);
        // One layer of 4 x 4 = 16 blocks is counted, all water
        when(gh.getBoundingBox()).thenReturn(new BoundingBox(0, 0, 0, 5, 5, 5));
        when(gh.getFloorHeight()).thenReturn(0);
        when(gh.getCeilingHeight()).thenReturn(1);
        when(gh.getArea()).thenReturn(20);
        Block water = mock(Block.class);
        when(water.getType()).thenReturn(Material.WATER);
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(water);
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
        return blocks.stream().filter(b -> {
            try {
                verify(b).setType(Material.ICE);
                return true;
            } catch (AssertionError e) {
                return false;
            }
        }).count();
    }

    @Test
    void testOnlySurplusFreezes() {
        // 50% of 20 = 10 water needed, 16 there, so 6 can freeze
        when(recipe.getWaterCoverage()).thenReturn(50);
        List<Block> blocks = surface(10, 0);
        assertTrue(tracker.freezeWater(gh, blocks));
        assertEquals(6, frozen(blocks));
    }

    @Test
    void testNoSurplusNothingFreezes() {
        // 80% of 20 = 16 water needed, exactly what is there
        when(recipe.getWaterCoverage()).thenReturn(80);
        List<Block> blocks = surface(10, 0);
        assertFalse(tracker.freezeWater(gh, blocks));
        assertEquals(0, frozen(blocks));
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
    void testNoWaterHitNoCount() {
        assertFalse(tracker.freezeWater(gh, new ArrayList<>()));
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
    }
}
