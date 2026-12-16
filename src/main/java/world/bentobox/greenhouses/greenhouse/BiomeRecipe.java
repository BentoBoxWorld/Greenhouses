package world.bentobox.greenhouses.greenhouse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World.Environment;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Cocoa;
import org.bukkit.block.data.type.GlowLichen;
import org.bukkit.entity.*;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import com.google.common.base.Enums;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;

import world.bentobox.bentobox.util.Util;
import world.bentobox.greenhouses.Greenhouses;
import world.bentobox.greenhouses.data.Greenhouse;
import world.bentobox.greenhouses.managers.EcoSystemManager.GrowthBlock;
import world.bentobox.greenhouses.managers.GreenhouseManager.GreenhouseResult;
import world.bentobox.greenhouses.world.AsyncWorldCache;

import org.eclipse.jdt.annotation.Nullable;

public class BiomeRecipe implements Comparable<BiomeRecipe> {
    private static final String CHANCE_FOR = "% chance for ";
    /**
     * Chances are added up as fractions, which do not add exactly: 18% + 2% + 20% + 20% + 20%
     * comes to a hair over 80%, so a final 20% would look like it went over 100%. Totals this
     * close to 100% are taken as 100%.
     */
    private static final double ROUNDING = 1e-9;
    private Greenhouses addon;
    private Biome type;
    private Material icon; // Biome icon for control panel
    private int priority;
    private String name;
    private String friendlyName;
    private String description = "";

    private static final List<Material> CEILING_PLANTS = new ArrayList<>();
    static {
        CEILING_PLANTS.add(Material.VINE);
        Enums.getIfPresent(Material.class, "SPORE_BLOSSOM").toJavaUtil().ifPresent(CEILING_PLANTS::add);
        Enums.getIfPresent(Material.class, "CAVE_VINES_PLANT").toJavaUtil().ifPresent(CEILING_PLANTS::add);
        Enums.getIfPresent(Material.class, "TWISTING_VINES_PLANT").toJavaUtil().ifPresent(CEILING_PLANTS::add);
        Enums.getIfPresent(Material.class, "WEEPING_VINES_PLANT").toJavaUtil().ifPresent(CEILING_PLANTS::add);
    }

    private static final List<BlockFace> ADJ_BLOCKS = Arrays.asList( BlockFace.DOWN, BlockFace.EAST, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.UP, BlockFace.WEST);
    private static final List<BlockFace> SIDE_BLOCKS = Arrays.asList( BlockFace.EAST, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.WEST);
    private static final List<Material> UNDERWATER_PLANTS;
    /**
     * Blocks that are always full of water, so count as space for water mobs. Waterlogged
     * blocks cannot be told apart by material and are not counted.
     */
    private static final Set<Material> WATER_BLOCKS = Set.of(Material.WATER, Material.BUBBLE_COLUMN,
            Material.KELP, Material.KELP_PLANT, Material.SEAGRASS, Material.TALL_SEAGRASS);
    static {
        List<Material> m = new ArrayList<>();
        Arrays.stream(Material.values()).filter(c -> c.name().contains("CORAL")).forEach(m::add);
        m.add(Material.SEA_LANTERN);
        m.add(Material.SEA_PICKLE);
        m.add(Material.SEAGRASS);
        m.add(Material.KELP);
        // Note: GLOW_LICHEN is deliberately NOT classed as underwater-only. It can grow on
        // exposed block faces on land as well as underwater, and placeLichen() handles both
        // (including waterlogging). Listing it here would route it into the underwater plant
        // tree and make canGrowOn() reject it on land - see issue #127.
        UNDERWATER_PLANTS = Collections.unmodifiableList(m);
    }

    // Content requirements
    // Material, Type, Qty. There can be more than one type of material required
    private final Map<Material, Integer> requiredBlocks = new EnumMap<>(Material.class);
    /**
     * Tree map of plants
     */
    private final TreeMap<Double, GreenhousePlant> plantTree = new TreeMap<>();
    private final TreeMap<Double, GreenhousePlant> underwaterPlants = new TreeMap<>();

    // Mobs
    // Entity Type, Material to Spawn on, Probability
    private final TreeMap<Double, GreenhouseMob> mobTree = new TreeMap<>();

    // Conversions
    // Original Material, Original Type, New Material, New Type, Probability
    private final Multimap<Material, GreenhouseBlockConversions> conversionBlocks = ArrayListMultimap.create();

    private int mobLimit;
    // Blocks per mob for water, lava and air mobs; 0 or less means they share the ground limit
    private final Map<MobHabitat, Integer> habitatMobLimits = new EnumMap<>(MobHabitat.class);
    private int waterCoverage;
    private int iceCoverage;
    private int lavaCoverage;

    private String permission = "";
    private final Random random = new Random();
    private int maxMob;


    /**
     * Create a degenerate recipe with nothing in it
     */
    public BiomeRecipe() {}

    /**
     * @param type - biome
     * @param priority - priority (higher is better)
     */
    public BiomeRecipe(Greenhouses addon, Biome type, int priority) {
        this.addon = addon;
        this.type = type;
        this.priority = priority;
        mobLimit = 9; // Default
    }

    private void startupLog(String message) {
        if (addon.getSettings().isStartupLog()) addon.log(message);
    }

    /**
     * @param oldMaterial - material that will convert
     * @param newMaterial - what it will convert to
     * @param convChance - percentage chance
     * @param localMaterial - what material must be next to it for conversion to happen
     */
    public void addConvBlocks(Material oldMaterial, Material newMaterial, double convChance, Material localMaterial) {
        double probability = Math.min(convChance/100 , 1D);
        conversionBlocks.put(oldMaterial, new GreenhouseBlockConversions(oldMaterial, newMaterial, probability, localMaterial));
        startupLog("   " + convChance + CHANCE_FOR + Util.prettifyText(oldMaterial.toString()) + " to convert to " + Util.prettifyText(newMaterial.toString()));
    }


    /**
     * @param mobType - entity type
     * @param mobProbability - relative probability
     * @param mobSpawnOn - material to spawn on
     * @return true if add is successful
     */
    public boolean addMobs(EntityType mobType, double mobProbability, Material mobSpawnOn, @Nullable Consumer<Entity> customizer) {
        startupLog("   " + mobProbability + CHANCE_FOR + Util.prettifyText(mobType.toString()) + " to spawn on " + Util.prettifyText(mobSpawnOn.toString())+ ".");
        double probability = mobProbability/100;
        double lastProb = mobTree.isEmpty() ? 0D : mobTree.lastKey();
        // Add up all the probabilities in the list so far
        if (fitsIn100Percent(lastProb, probability)) {
            // Add to probability tree
            mobTree.put(lastProb + probability, new GreenhouseMob(mobType, mobSpawnOn, customizer));
            return true;
        } else {
            addon.logError("Mob chances add up to > 100% in " + type.name() + " biome recipe! Skipping " + mobType);
            return false;
        }
    }

    public boolean addMobs(EntityType mobType, double mobProbability, Material mobSpawnOn) {
        return addMobs(mobType, mobProbability, mobSpawnOn, null);
    }

    /**
     * @param total       the chances added so far, as a fraction
     * @param probability the next chance, as a fraction
     * @return true if adding it keeps the total at or under 100%, allowing for rounding
     */
    static boolean fitsIn100Percent(double total, double probability) {
        return total + probability <= 1D + ROUNDING;
    }

    /**
     * Creates a list of plants that can grow, the probability and what they must grow on.
     * Data is drawn from the file biomes.yml
     * @param plantMaterial - plant type
     * @param plantProbability - probability of growing
     * @param plantGrowOn - material on which it must grow
     * @return true if add is successful
     */
    public boolean addPlants(Material plantMaterial, double plantProbability, Material plantGrowOn) {
        double probability = plantProbability/100;
        TreeMap<Double, GreenhousePlant> map = UNDERWATER_PLANTS.contains(plantMaterial) ? underwaterPlants : plantTree;
        // Add up all the probabilities in the list so far
        double lastProb = map.isEmpty() ? 0D : map.lastKey();
        if (fitsIn100Percent(lastProb, probability)) {
            // Add to probability tree
            map.put(lastProb + probability, new GreenhousePlant(plantMaterial, plantGrowOn));
        } else {
            addon.logError("Plant chances add up to > 100% in " + type.name() + " biome recipe! Skipping "
                    + plantMaterial.toString());
            return false;
        }
        startupLog("   " + plantProbability + CHANCE_FOR + Util.prettifyText(plantMaterial.toString()) + " to grow on " + Util.prettifyText(plantGrowOn.toString()));
        return true;
    }

    /**
     * @param blockMaterial - block material
     * @param blockQty - number of blocks required
     */
    public void addReqBlocks(Material blockMaterial, int blockQty) {
        requiredBlocks.put(blockMaterial, blockQty);
        startupLog("   " + blockMaterial + " x " + blockQty);
    }

    /**
     * Checks greenhouse meets recipe requirements.
     * @return GreenhouseResult - result
     */
    public CompletableFuture<Set<GreenhouseResult>> checkRecipe(Greenhouse gh) {
        CompletableFuture<Set<GreenhouseResult>> r = new CompletableFuture<>();
        if (addon == null) {
            // The no-arg constructor produces a degenerate recipe, handed out by
            // Greenhouse#getBiomeRecipe when the recipe named in the database is not in
            // biomes.yml. It has no addon, so there is nothing to check against.
            r.complete(Collections.singleton(GreenhouseResult.FAIL_UNKNOWN_RECIPE));
            return r;
        }
        Bukkit.getScheduler().runTaskAsynchronously(addon.getPlugin(), () -> checkRecipeAsync(r, gh));
        return r;

    }

    /**
     * Check greenhouse meets recipe requirements. Expected to be run async.
     * @param r - future to complete when done
     * @param gh - greenhouse
     * @return set of results from the check
     */
    private Set<GreenhouseResult> checkRecipeAsync(CompletableFuture<Set<GreenhouseResult>> r, Greenhouse gh) {
        AsyncWorldCache cache = new AsyncWorldCache(addon, gh.getWorld());
        long area = gh.getArea();

        // Look through the greenhouse and count what is in there
        Map<Material, Integer> blockCount = countBlocks(gh, cache);
        // Remember how much water and lava there is, for the water and lava mob limits
        gh.setWaterBlocks(WATER_BLOCKS.stream().mapToInt(m -> blockCount.getOrDefault(m, 0)).sum());
        gh.setLavaBlocks(blockCount.getOrDefault(Material.LAVA, 0));

        // Calculate % water, ice and lava ratios and check them
        Set<GreenhouseResult> result = checkRatios(blockCount, area);

        // Compare to the required blocks
        Map<Material, Integer> missingBlocks = requiredBlocks.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue() - blockCount.getOrDefault(e.getKey(), 0)));
        // Remove any entries that are 0 or less
        missingBlocks.values().removeIf(v -> v <= 0);
        if (!missingBlocks.isEmpty()) {
            result.add(GreenhouseResult.FAIL_INSUFFICIENT_BLOCKS);
            gh.setMissingBlocks(missingBlocks);
        }
        // Return to main thread to complete
        Bukkit.getScheduler().runTask(addon.getPlugin(), () -> r.complete(result));
        return result;
    }

    private Set<GreenhouseResult> checkRatios(Map<Material, Integer> blockCount, long area) {
        Set<GreenhouseResult> result = new HashSet<>();
        int water = blockCount.entrySet().stream().filter(en -> en.getKey().equals(Material.WATER)
                || en.getKey().equals(Material.BUBBLE_COLUMN))
                .mapToInt(Map.Entry::getValue).sum();
        double waterRatio = (double)water/(double)area * 100;
        double lavaRatio = (double)blockCount.getOrDefault(Material.LAVA, 0)/area * 100;
        int ice = blockCount.entrySet().stream().filter(en -> en.getKey().equals(Material.ICE)
                || en.getKey().equals(Material.BLUE_ICE)
                || en.getKey().equals(Material.PACKED_ICE))
                .mapToInt(Map.Entry::getValue).sum();
        double iceRatio = (double)ice/(double)area * 100;

        // Check required ratios - a zero means none of these are allowed, e.g.desert has no water
        if (waterCoverage == 0 && waterRatio > 0) {
            result.add(GreenhouseResult.FAIL_NO_WATER);
        }
        if (lavaCoverage == 0 && lavaRatio > 0) {
            result.add(GreenhouseResult.FAIL_NO_LAVA);
        }
        if (iceCoverage == 0 && iceRatio > 0) {
            result.add(GreenhouseResult.FAIL_NO_ICE);
        }
        if (waterCoverage > 0 && waterRatio < waterCoverage) {
            result.add(GreenhouseResult.FAIL_INSUFFICIENT_WATER);
        }
        if (lavaCoverage > 0 && lavaRatio < lavaCoverage) {
            result.add(GreenhouseResult.FAIL_INSUFFICIENT_LAVA);
        }
        if (iceCoverage > 0 && iceRatio < iceCoverage) {
            result.add(GreenhouseResult.FAIL_INSUFFICIENT_ICE);
        }
        return result;
    }

    private Map<Material, Integer> countBlocks(Greenhouse gh, AsyncWorldCache cache) {
        Map<Material, Integer> blockCount = new EnumMap<>(Material.class);
        int stillWater = 0;
        for (int y = gh.getFloorHeight(); y< gh.getCeilingHeight();y++) {
            for (int x = (int) (gh.getBoundingBox().getMinX()+1); x < gh.getBoundingBox().getMaxX(); x++) {
                for (int z = (int) (gh.getBoundingBox().getMinZ()+1); z < gh.getBoundingBox().getMaxZ(); z++) {
                    Material t = cache.getBlockType(x, y, z);
                    if (!t.equals(Material.AIR)) {
                        blockCount.putIfAbsent(t, 0);
                        blockCount.merge(t, 1, Integer::sum);
                    }
                    if (t.equals(Material.BUBBLE_COLUMN) || (t.equals(Material.WATER) && cache.isWaterSource(x, y, z))) {
                        stillWater++;
                    }
                }
            }
        }
        // Water that cannot drain away, used to decide how much may freeze
        gh.setStillWaterBlocks(stillWater);
        return blockCount;
    }

    /**
     * Check if block should be converted
     * @param b - block to check
     */
    public void convertBlock(Block b) {
        Material bType  = b.getType();
        // Check if there is a block conversion for this block, as while the rest of the method won't do anything if .get() returns nothing anyway it still seems to be quite expensive
        if(conversionBlocks.keySet().contains(bType)) {
            for(GreenhouseBlockConversions conversionOption : conversionBlocks.get(bType)) {
                rollTheDice(b, conversionOption);
            }
        }
    }

    private void rollTheDice(Block b, GreenhouseBlockConversions conversionOption) {
        // Roll the dice before bothering with checking the surrounding block as I think it's more common for greenhouses to be filled with convertable blocks and thus this dice roll wont be "wasted"
        if(ThreadLocalRandom.current().nextDouble() < conversionOption.probability()) {
            // Check if any of the adjacent blocks matches the required LocalMaterial, if there are any required LocalMaterials
            if(conversionOption.localMaterial() != null) {
                for(BlockFace adjacentBlock : ADJ_BLOCKS) {
                    if(b.getRelative(adjacentBlock).getType() == conversionOption.localMaterial()) {
                        b.setType(conversionOption.newMaterial());
                        break;
                    }
                }
            } else {
                b.setType(conversionOption.newMaterial());
            }
        }

    }

    /**
     * @return the type
     */
    public Biome getBiome() {
        return type;
    }

    /**
     * @return true if there are blocks to convert for this biome
     */
    public boolean getBlockConvert() {
        return !conversionBlocks.isEmpty();
    }

    /**
     * @return the friendly name
     */
    public String getFriendlyName() {
        return friendlyName;
    }

    /**
     * @return the iceCoverage
     */
    public int getIceCoverage() {
        return iceCoverage;
    }

    /**
     * @return the icon
     */
    public Material getIcon() {
        return icon;
    }

    /**
     * @return the lavaCoverage
     */
    public int getLavaCoverage() {
        return lavaCoverage;
    }

    /**
     * @return the mobLimit
     */
    public int getMobLimit() {
        return mobLimit;
    }

    /**
     * @return the name
     */
    public String getName() {
        return name;
    }

    /**
     * @return the permission
     */
    public String getPermission() {
        return permission;
    }

    /**
     * @return the priority
     */
    public int getPriority() {
        return priority;
    }

    /**
     * Spawn a mob on block b if it makes sense and random change suggests it
     * @param b - block
     * @return true if a mob was spawned, false if none was chosen, the spawn was cancelled,
     *         or the mob did not fit inside the greenhouse
     */
    public boolean spawnMob(Block b) {
        return spawnMob(b, m -> true);
    }

    /**
     * Spawn a mob on block b if it makes sense and random chance suggests it. The mob is
     * chosen first; if {@code allowed} rejects it nothing spawns, so a full habitat does not
     * change the odds of the other mobs.
     * @param b - block
     * @param allowed - whether the chosen mob may spawn, e.g. whether its habitat has room
     * @return true if a mob was spawned
     */
    public boolean spawnMob(Block b, Predicate<GreenhouseMob> allowed) {
        if (b.getY() == 0) {
            return false;
        }
        // Center spawned mob
        Location spawnLoc = b.getLocation().clone().add(new Vector(0.5, 0, 0.5));
        return getRandomMob()
                // Check if the spawn on block matches, if it exists
                .filter(m -> Optional.of(m.mobSpawnOn())
                        .map(getEffectiveBlock(b.getRelative(BlockFace.DOWN))::equals)
                        .orElse(true))
                .filter(allowed)

                // If spawn occurs, check if it can fit inside greenhouse
                .map(m -> {
                    Entity entity = b.getWorld().spawnEntity(spawnLoc, m.mobType());
                    if (entity.isDead()) {
                        // The spawn was cancelled by another plugin (e.g. Limits at its cap).
                        // The entity was discarded without ever entering the world, so do not
                        // touch it further: calling remove() on it fires a second
                        // EntityRemoveEvent that other plugins would count as a real removal.
                        return false;
                    }
                    if (m.customizer() != null) {
                        m.customizer().accept(entity);
                    }
                    preventZombie(entity);
                    return addon
                            .getManager()
                            .getMap()
                            .getGreenhouse(b.getLocation()).map(gh -> {
                                if (!gh.getInternalBoundingBox().contains(entity.getBoundingBox())) {
                                    entity.remove();
                                    return false;
                                }
                                return true;
                            }).orElse(false);
                }).orElse(false);
    }

    /**
     * Get the effective block material, allowing bubble columns to act as water.
     * @param b - block to check
     * @return the block
     */
    private Material getEffectiveBlock(Block b) {
        // Treat Bubble Column as water
        if (b.getType() == Material.BUBBLE_COLUMN) {
            return Material.WATER;
        }
        return b.getType();
    }

    /**
     * Prevent hoglins and piglins from zombifying if they spawn in the overworld
     * @param entity - spawned entity
     */
    private void preventZombie(Entity entity) {
        if (!entity
                .getWorld()
                .getEnvironment()
                .equals(Environment.NORMAL) ||
                !Enums.getIfPresent(EntityType.class, "PIGLIN")
                .isPresent()) {
            return;
        }

        if (entity instanceof Piglin p) {
            p.setImmuneToZombification(true);
            return;
        }
        if (entity instanceof Hoglin h) {
            h.setImmuneToZombification(true);
        }
    }

    /**
     * @return a mob that can spawn in the greenhouse
     */
    private Optional<GreenhouseMob> getRandomMob() {
        // Return a random mob that can spawn in the biome or empty
        Double key = mobTree.ceilingKey(random.nextDouble());
        return key == null ? Optional.empty() : Optional.ofNullable(mobTree.get(key));
    }

    private Optional<GreenhousePlant> getRandomPlant(boolean underwater) {
        // Grow a random plant that can grow
        double r = random.nextDouble();
        Double key = underwater ? underwaterPlants.ceilingKey(r) : plantTree.ceilingKey(r);
        if (key == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(underwater ? underwaterPlants.get(key) : plantTree.get(key));
    }

    /**
     * @return a list of blocks that are required for this recipe
     */
    public List<String> getRecipeBlocks() {
        return requiredBlocks.entrySet().stream().map(en -> Util.prettifyText(en.getKey().toString()) + " x " + en.getValue()).toList();
    }

    /**
     * @return the waterCoverage
     */
    public int getWaterCoverage() {
        return waterCoverage;
    }

    /**
     * Plants a plant on block bl if it makes sense.
     * @param block - block that can have growth
     * @param underwater - if the block is underwater or not
     * @param bb - greenhouse internal bounding box for double-plant validation
     * @return true if successful
     */
    public boolean growPlant(GrowthBlock block, boolean underwater, BoundingBox bb) {
        Block bl = block.block();
        return getRandomPlant(underwater).map(p -> {
            if (bl.getY() != 0 && canGrowOn(block, p) && plantIt(bl, p, bb)) {
                bl.getWorld().spawnParticle(Particle.ASH, bl.getLocation(), 10, 2, 2, 2);
                return true;
            }
            return false;
        }).orElse(false);
    }

    /**
     * Plants the plant
     * @param bl - block to turn into a plant
     * @param p - the greenhouse plant to be grown
     * @param bb - greenhouse internal bounding box for double-plant validation
     * @return true if successful, false if not
     */
    private boolean plantIt(Block bl, GreenhousePlant p, BoundingBox bb) {
        boolean underwater = bl.getType().equals(Material.WATER);
        BlockData dataBottom = p.plantMaterial().createBlockData();
        // Only plant where the plant can stay. Mushrooms, for example, pop off grass in bright
        // light at the next block update. Lichen and cocoa find their own spots.
        if (!p.plantMaterial().equals(Material.GLOW_LICHEN) && !p.plantMaterial().equals(Material.COCOA)
                && !dataBottom.isSupported(bl)) {
            return false;
        }
        // Check if this is a double-height plant
        if (dataBottom instanceof Bisected bi) {
            // Double-height plant
            bi.setHalf(Bisected.Half.BOTTOM);
            BlockData dataTop = p.plantMaterial().createBlockData();
            ((Bisected) dataTop).setHalf(Bisected.Half.TOP);
            Block upper = bl.getRelative(BlockFace.UP);
            if (upper.getType().equals(Material.AIR) && bb.contains(upper.getX(), upper.getY(), upper.getZ())) {
                bl.setBlockData(dataBottom, false);
                upper.setBlockData(dataTop, false);
            } else {
                return false; // No room or outside greenhouse
            }
        } else if (p.plantMaterial().equals(Material.GLOW_LICHEN)) {
            return placeLichen(bl);
        } else if (p.plantMaterial().equals(Material.COCOA)) {
            return placeCocoa(bl);
        } else {
            if (dataBottom instanceof Waterlogged wl) {
                wl.setWaterlogged(underwater);
                bl.setBlockData(wl, false);
            } else {
                // Single height plant
                bl.setBlockData(dataBottom, false);
            }
        }
        return true;
    }

    private boolean placeCocoa(Block bl) {
        // Get the source block below this one
        Block b = bl.getRelative(BlockFace.DOWN);
        if (!b.getType().equals(Material.JUNGLE_LOG)) {
            return false;
        }
        // Find a spot for cocoa
        BlockFace d = null;
        for (BlockFace adj : SIDE_BLOCKS) {
            if (b.getRelative(adj).getType().equals(Material.AIR)) {
                d = adj;
                break;
            }
        }
        if (d == null) {
            return false;
        }
        Block bb = b.getRelative(d);
        bb.setType(Material.COCOA);
        BlockFace opp = d.getOppositeFace();

        if(bb.getBlockData() instanceof Cocoa v){
            v.setFacing(opp);
            bb.setBlockData(v);
            bb.getState().setBlockData(v);
            bb.getState().update(true);
            return true;
        }
        return false;
    }

    /**
     * Handles the placing of Glow Lichen. This needs to stick to a block rather than grow on it.
     * If the block is set to Glow Lichen then it appears as an air block with 6 sides of lichen so
     * they need to be switched off and only the side next to the block should be set.
     * @param bl - block where plants would usually be placed
     * @return true if successful, false if not
     */
    private boolean placeLichen(Block bl) {
        // Get the source block below this one
        Block b = bl.getRelative(BlockFace.DOWN);

        // Find a spot for licen
        BlockFace d = null;
        boolean waterLogged = false;
        for (BlockFace adj : ADJ_BLOCKS) {
            Material adjType = b.getRelative(adj).getType();
            if (adjType.equals(Material.AIR) || adjType.equals(Material.WATER)) {
                d = adj;
                if (adjType.equals(Material.WATER)) {
                    waterLogged = true;
                }
                break;
            }
        }
        if (d == null) {
            return false;
        }
        Block bb = b.getRelative(d);
        bb.setType(Material.GLOW_LICHEN);
        BlockFace opp = d.getOppositeFace();

        if(bb.getBlockData() instanceof GlowLichen v){
            for (BlockFace f : v.getAllowedFaces()) {
                v.setFace(f, false);
            }
            v.setFace(opp, true);
            v.setWaterlogged(waterLogged);
            bb.setBlockData(v);
            bb.getState().setBlockData(v);
            bb.getState().update(true);
            return true;
        }
        return false;
    }

    /**
     * Checks if a particular plant can group at the location of a block
     * @param block - block being checked
     * @param p - greenhouse plant
     * @return true if it can be grown otherwise false
     */
    private boolean canGrowOn(GrowthBlock block, GreenhousePlant p) {
        // Ceiling plants can only grow on ceiling blocks
        if (CEILING_PLANTS.contains(p.plantMaterial()) && Boolean.TRUE.equals(block.floor())) {
            return false;
        }
        // Underwater plants can only be placed in water and regular plants cannot be placed in water
        if (block.block().getType().equals(Material.WATER)) {
            if (!UNDERWATER_PLANTS.contains(p.plantMaterial())) {
                return false;
            }
        } else if (UNDERWATER_PLANTS.contains(p.plantMaterial())) {
            return false;
        }

        return p.plantGrownOn().equals(block.block().getRelative(Boolean.TRUE.equals(block.floor()) ?
                BlockFace.DOWN :
                    BlockFace.UP).getType());
    }

    /**
     * @param friendlyName - set the friendly name
     */
    /**
     * @return the description shown in the recipe panel: plain text or MiniMessage, empty for none
     */
    public String getDescription() {
        return description;
    }

    /**
     * @param description the description shown in the recipe panel, or null for none
     */
    public void setDescription(String description) {
        this.description = description == null ? "" : description;
    }

    public void setFriendlyName(String friendlyName) {
        this.friendlyName = friendlyName;
    }
    /**
     * @param iceCoverage the ice coverage to set
     */
    public void setIcecoverage(int iceCoverage) {
        if (iceCoverage == 0) {
            startupLog("   No Ice Allowed");
        } else if (iceCoverage > 0) {
            startupLog("   Ice > " + iceCoverage + "%");
        }
        this.iceCoverage = iceCoverage;
    }

    /**
     * @param icon the icon to set
     */
    public void setIcon(Material icon) {
        this.icon = icon;
    }

    /**
     * @param lavaCoverage the lava coverage to set
     */
    public void setLavacoverage(int lavaCoverage) {
        if (lavaCoverage == 0) {
            startupLog("   No Lava Allowed");
        } else if (lavaCoverage > 0) {
            startupLog("   Lava > " + lavaCoverage + "%");
        }
        this.lavaCoverage = lavaCoverage;
    }

    /**
     * @param mobLimit the mobLimit to set
     */
    public void setMobLimit(int mobLimit) {
        this.mobLimit = mobLimit;
    }

    /**
     * Get the mob limit for a habitat: the number of blocks of that habitat's space each mob
     * needs (floor area, water blocks, lava blocks or internal volume).
     * @param habitat - habitat
     * @return blocks per mob; 0 means the habitat has no limit of its own and its mobs share the
     *         ground limit. {@link MobHabitat#GROUND} returns {@link #getMobLimit()}.
     */
    public int getMobLimit(MobHabitat habitat) {
        return habitat == MobHabitat.GROUND ? mobLimit : habitatMobLimits.getOrDefault(habitat, 0);
    }

    /**
     * Set the mob limit for a habitat. See {@link #getMobLimit(MobHabitat)}.
     * @param habitat - habitat
     * @param limit - blocks per mob; 0 or less to share the ground limit
     */
    public void setMobLimit(MobHabitat habitat, int limit) {
        if (habitat == MobHabitat.GROUND) {
            mobLimit = limit;
        } else if (limit > 0) {
            startupLog("   " + Util.prettifyText(habitat.name()) + " mobs: 1 per " + limit + " blocks");
            habitatMobLimits.put(habitat, limit);
        } else {
            habitatMobLimits.remove(habitat);
        }
    }

    /**
     * Get the habitat whose limit a mob type counts against. This is the mob's own habitat if
     * this recipe sets a limit for it, otherwise the ground.
     * @param mobType - entity type
     * @return habitat, {@link MobHabitat#GROUND} if the mob is not in this recipe
     */
    public MobHabitat getMobPool(EntityType mobType) {
        return mobTree.values().stream().filter(m -> m.mobType() == mobType).findFirst()
                .map(MobHabitat::of)
                .filter(h -> getMobLimit(h) > 0)
                .orElse(MobHabitat.GROUND);
    }

    /**
     * @param name the name to set
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * @param permission the permission to set
     */
    public void setPermission(String permission) {
        this.permission = permission;
    }

    /**
     * @param priority the priority to set
     */
    public void setPriority(int priority) {
        this.priority = priority;
    }

    /**
     * @param type the type to set
     */
    public void setType(Biome type) {
        this.type = type;
    }

    /**
     * @param waterCoverage the water coverage to set
     */
    public void setWatercoverage(int waterCoverage) {
        if (waterCoverage == 0) {
            startupLog("   No Water Allowed");
        } else if (waterCoverage > 0) {
            startupLog("   Water > " + waterCoverage + "%");
        }
        this.waterCoverage = waterCoverage;
    }

    /**
     * Recipes sort by descending priority, which is how the best match is picked when no
     * specific recipe is requested. Note that this ordering is deliberately inconsistent with
     * {@link #equals(Object)}: two different recipes may share a priority, but they are only
     * equal if they are the same named recipe.
     */
    @Override
    public int compareTo(BiomeRecipe o) {
        return Integer.compare(o.getPriority(), this.getPriority());
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof BiomeRecipe other)) {
            return false;
        }
        // A recipe is identified by its name in biomes.yml
        return Objects.equals(name, other.name);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name);
    }


    /**
     * @return true if this recipe has no mobs that may spawn
     */
    public boolean noMobs() {
        return mobTree.isEmpty();
    }

    /**
     * @return the mob types that may spawn due to this recipe
     */
    public Set<EntityType> getMobTypes() {
        return mobTree.values().stream().map(GreenhouseMob::mobType).collect(Collectors.toSet());
    }

    /**
     * @return the blocks this recipe needs inside the greenhouse, with the minimum count of each
     */
    public Map<Material, Integer> getRequiredBlocks() {
        return Collections.unmodifiableMap(requiredBlocks);
    }

    /**
     * @return true if this recipe grows any plants
     */
    public boolean hasPlants() {
        return !plantTree.isEmpty() || !underwaterPlants.isEmpty();
    }

    /**
     * @return the blocks plants in this recipe grow on
     */
    public Set<Material> getPlantGrowOn() {
        return java.util.stream.Stream.concat(plantTree.values().stream(), underwaterPlants.values().stream())
                .map(GreenhousePlant::plantGrownOn).collect(Collectors.toCollection(() -> EnumSet.noneOf(Material.class)));
    }

    /**
     * @return the blocks mobs in this recipe spawn on
     */
    public Set<Material> getMobSpawnOn() {
        return mobTree.values().stream().map(GreenhouseMob::mobSpawnOn)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(Material.class)));
    }

    /**
     * Set the maximum number of mobs in a greenhouse
     * @param maxMob maximum
     */
    public void setMaxMob(int maxMob) {
        this.maxMob = maxMob;
    }

    /**
     * @return the maxMob
     */
    public int getMaxMob() {
        return maxMob;
    }


}
