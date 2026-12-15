package world.bentobox.greenhouses.managers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.util.BoundingBox;

import world.bentobox.bentobox.api.events.BentoBoxReadyEvent;
import world.bentobox.bentobox.database.Database;
import world.bentobox.bentobox.database.objects.Island;
import world.bentobox.greenhouses.Greenhouses;
import world.bentobox.greenhouses.data.Greenhouse;
import world.bentobox.greenhouses.greenhouse.BiomeRecipe;
import world.bentobox.greenhouses.listeners.GreenhouseEvents;
import world.bentobox.greenhouses.listeners.GreenhouseGuard;
import world.bentobox.greenhouses.listeners.IslandChangeEvents;
import world.bentobox.greenhouses.listeners.SnowTracker;

public class GreenhouseManager implements Listener {

    /**
     * Placeholder used in log messages when a greenhouse's details cannot be determined
     */
    private static final String UNKNOWN = "unknown";

    /**
     * Result of greenhouse making
     *
     */
    public enum GreenhouseResult {
        FAIL_NO_ROOF,
        FAIL_BELOW,
        FAIL_BLOCKS_ABOVE,
        FAIL_HOLE_IN_WALL,
        FAIL_HOLE_IN_ROOF,
        FAIL_UNEVEN_WALLS,
        FAIL_BAD_ROOF_BLOCKS,
        FAIL_BAD_WALL_BLOCKS,
        FAIL_TOO_MANY_DOORS,
        FAIL_TOO_MANY_HOPPERS,
        FAIL_NO_WATER,
        FAIL_NO_LAVA,
        FAIL_NO_ICE,
        FAIL_INSUFFICIENT_WATER,
        FAIL_INSUFFICIENT_LAVA,
        FAIL_INSUFFICIENT_ICE,
        FAIL_NO_ISLAND,
        FAIL_OVERLAPPING,
        NULL,
        SUCCESS,
        FAIL_NO_RECIPE_FOUND,
        FAIL_INSUFFICIENT_BLOCKS,
        FAIL_NO_WORLD, FAIL_UNKNOWN_RECIPE
    }

    /**
     * A greenhouse record that is in the database but could not be loaded into the map, paired
     * with the reason it was rejected. These are kept in memory so that admins can inspect and
     * delete them at runtime rather than having to hand-edit the database.
     *
     * @param greenhouse - the rejected greenhouse
     * @param reason - why it could not be loaded
     */
    public record UnloadedGreenhouse(Greenhouse greenhouse, GreenhouseResult reason) {}

    private final Greenhouses addon;
    // Greenhouses
    private final GreenhouseMap map;
    private final Database<Greenhouse> handler;
    private EcoSystemManager ecoMgr;
    // Records in the database that could not be loaded. Kept for admin diagnostics.
    private final List<UnloadedGreenhouse> unloaded = new ArrayList<>();

    public GreenhouseManager(Greenhouses addon) {
        this(addon, new Database<>(addon, Greenhouse.class));
    }

    /**
     * Constructor that takes the database handler, for testing.
     * @param addon - addon
     * @param handler - database handler
     */
    GreenhouseManager(Greenhouses addon, Database<Greenhouse> handler) {
        this.addon = addon;
        this.handler = handler;
        map = new GreenhouseMap(addon);
    }

    @EventHandler
    public void startManager(BentoBoxReadyEvent e) {
        loadGreenhouses();
        // Start ecosystems
        ecoMgr = new EcoSystemManager(addon, this);
        ecoMgr.setup();
        // Register listeners
        addon.registerListener(new SnowTracker(addon));
        addon.registerListener(new GreenhouseEvents(addon));
        addon.registerListener(new GreenhouseGuard(addon));
        addon.registerListener(new IslandChangeEvents(addon));
    }

    public GreenhouseMap getMap() {
        return map;
    }

    /**
     * Records that are in the database but are not loaded into the map, with the reason why.
     * @return unmodifiable list of unloaded greenhouses
     */
    public List<UnloadedGreenhouse> getUnloaded() {
        return Collections.unmodifiableList(unloaded);
    }

    /**
     * Reload all greenhouses from the database, re-applying biomes. Any records that cannot be
     * loaded are recorded in {@link #getUnloaded()}.
     */
    public void reload() {
        loadGreenhouses();
    }

    /**
     * Load all known greenhouses
     */
    private void loadGreenhouses() {
        map.clear();
        unloaded.clear();
        addon.log("Loading greenhouses...");
        List<Greenhouse> toBeRemoved = new ArrayList<>();
        // Sort by unique ID so that load order - and therefore which of a pair of overlapping
        // greenhouses wins - is stable across restarts and independent of the database's
        // iteration order.
        List<Greenhouse> toLoad = new ArrayList<>(handler.loadObjects());
        toLoad.sort(Comparator.comparing(Greenhouse::getUniqueId));
        int overlaps = 0;
        for (Greenhouse g : toLoad) {
            // Grab the conflict before addGreenhouse so it can be reported if the add fails
            Optional<Greenhouse> overlapping = map.getOverlappingGreenhouse(g);
            GreenhouseResult result = map.addGreenhouse(g);
            switch (result) {
            case FAIL_NO_ISLAND ->
            // Delete the failed greenhouse
            toBeRemoved.add(g);
            case FAIL_OVERLAPPING -> {
                overlaps++;
                unloaded.add(new UnloadedGreenhouse(g, result));
                addon.logError("Greenhouse overlaps with another greenhouse. Skipping...");
                addon.logError("  Skipped:  " + describe(g));
                overlapping.ifPresent(o -> addon.logError("  Overlaps: " + describe(o)));
                addon.logError("  To fix, run '/<gamemodeadmin> greenhouses delete " + g.getUniqueId()
                        + "' or delete one of these records from the Greenhouses database table.");
            }
            case NULL -> {
                unloaded.add(new UnloadedGreenhouse(g, result));
                addon.logError("Null location of greenhouse. Cannot load. Skipping...");
            }
            case SUCCESS -> activateGreenhouse(g);
            case FAIL_NO_WORLD -> {
                unloaded.add(new UnloadedGreenhouse(g, result));
                addon.logError("Database contains greenhouse for a non-loaded world. Skipping...");
            }
            case FAIL_UNKNOWN_RECIPE -> {
                unloaded.add(new UnloadedGreenhouse(g, result));
                addon.logError("Greenhouse uses a recipe that does not exist in the biomes.yml. Skipping...");
                addon.logError("Greenhouse Id " + g.getUniqueId());
            }
            default -> {
                // Every other result is either impossible here or needs no action
            }
            }
        }
        addon.log("Loaded " + map.getSize() + " greenhouses out of " + toLoad.size() + " in the database.");
        if (overlaps > 0) {
            addon.logError(overlaps + " greenhouse(s) were skipped because they overlap another greenhouse."
                    + " See the details above. These will be reported again on every restart until the"
                    + " duplicate records are removed from the database.");
        }
        // Remove the old or outdated greenhouses
        toBeRemoved.forEach(handler::deleteObject);
    }

    /**
     * Find a greenhouse by its unique ID. Both loaded greenhouses and records that failed to
     * load are searched. The ID may be abbreviated as long as it matches exactly one record.
     * @param id - unique ID, or a unique prefix of one
     * @return the greenhouse, or empty if no record matches or the prefix is ambiguous
     */
    public Optional<Greenhouse> getGreenhouseById(String id) {
        if (id == null || id.isEmpty()) {
            return Optional.empty();
        }
        String lower = id.toLowerCase(Locale.ENGLISH);
        List<Greenhouse> matches = Stream
                .concat(map.getGreenhouses().stream(), unloaded.stream().map(UnloadedGreenhouse::greenhouse))
                .filter(g -> g.getUniqueId().toLowerCase(Locale.ENGLISH).startsWith(lower)).toList();
        // An ambiguous prefix is not a match - deleting the wrong greenhouse is unrecoverable
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    /**
     * Delete a greenhouse record by unique ID, whether or not it is loaded. Loaded greenhouses
     * have their biome reset; unloaded records never had their biome applied, so only the
     * database record is removed.
     * @param id - unique ID, or a unique prefix of one
     * @return true if a record was found and deleted
     */
    public boolean deleteById(String id) {
        return getGreenhouseById(id).map(gh -> {
            if (unloaded.removeIf(u -> u.greenhouse().equals(gh))) {
                // Never activated, so there is no biome to put back
                handler.deleteObject(gh);
            } else {
                removeGreenhouse(gh);
            }
            return true;
        }).orElse(false);
    }

    /**
     * Describes a greenhouse for logging and admin commands - unique ID, recipe, owner, world,
     * location and bounding box.
     * @param gh - greenhouse
     * @return human readable, single-line description
     */
    public String describe(Greenhouse gh) {
        Location loc = gh.getLocation();
        String world = loc == null || loc.getWorld() == null ? UNKNOWN : loc.getWorld().getName();
        String position = loc == null ? UNKNOWN : loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
        String owner = loc == null ? UNKNOWN
                : addon.getIslands().getIslandAt(loc).map(Island::getOwner).map(uuid -> addon.getPlayers().getName(uuid)
                        + " (" + uuid + ")").orElse("unowned");
        BoundingBox bb = gh.getBoundingBox();
        return "id=" + gh.getUniqueId() + ", recipe=" + gh.getBiomeRecipeName() + ", owner=" + owner + ", world="
                + world + ", location=" + position + ", bbox=[" + (int) bb.getMinX() + "," + (int) bb.getMinY() + ","
                + (int) bb.getMinZ() + " -> " + (int) bb.getMaxX() + "," + (int) bb.getMaxY() + "," + (int) bb.getMaxZ()
                + "]";
    }

    /**
     * Removes the greenhouse from the world and resets biomes
     * @param gh - greenhouse
     */
    public void removeGreenhouse(Greenhouse gh) {
        handler.deleteObject(gh);
        map.removeGreenhouse(gh);
        final Biome originalBiome = gh.getOriginalBiome();
        if (originalBiome == null) {
            addon.logError("Greenhouse had no original biome: " + gh.getLocation());
            return;
        }
        final Location location = gh.getLocation();
        final World world = location == null ? null : location.getWorld();
        if (world == null) {
            // Greenhouse is messed up. It's being deleted anyway.
            return;
        }
        addon.log("Returning biome to original state: " + originalBiome);
        final BoundingBox bb = gh.getBoundingBox();
        for (int x = (int)bb.getMinX(); x<= (int)bb.getMaxX(); x+=4) {
            for (int z = (int)bb.getMinZ(); z<= (int)bb.getMaxZ(); z+=4) {
                for (int y = (int)bb.getMinY(); y<= (int)bb.getMaxY(); y+=4) {
                    // Set back to the original biome
                    world.setBiome(x, y, z, originalBiome);
                }
            }
        }
    }


    /**
     * Checks that a greenhouse meets specs and makes it
     * If type is stated then only this specific type will be checked
     * @param location - location to start search from
     * @param greenhouseRecipe - recipe requested, or null for a best-effort search
     * @return - future greenhouse result {@link GhResult}
     */
    public CompletableFuture<GhResult> tryToMakeGreenhouse(Location location, BiomeRecipe greenhouseRecipe) {
        CompletableFuture<GhResult> r = new CompletableFuture<>();
        GreenhouseFinder finder = new GreenhouseFinder(addon);
        finder.find(location).thenAccept(resultSet -> {
            if (!resultSet.isEmpty()) {
                // Failure!
                r.complete(new GhResult().setFinder(finder).setResults(resultSet));
                return;
            }
            // Check if the greenhouse meets the requested recipe
            if (greenhouseRecipe != null) {
                checkRecipe(finder, greenhouseRecipe, resultSet).thenAccept(r::complete);
                return;
            }
            // Try ordered recipes
            findRecipe(finder).thenAccept(rs -> {
                resultSet.addAll(rs);
                r.complete(new GhResult().setFinder(finder).setResults(resultSet));
            });

        });
        return r;
    }

    /**
     * Tries to match the greenhouse to a recipe by going through all of them in order
     * @param finder - finder object
     */
    private CompletableFuture<Set<GreenhouseResult>> findRecipe(GreenhouseFinder finder) {
        CompletableFuture<Set<GreenhouseResult>> r = new CompletableFuture<>();
        // Get sorted list of all recipes. This must stay mutable - findRecipe pops the head off
        // it as it works through the recipes, so Stream.toList() would throw here.
        List<BiomeRecipe> list = new ArrayList<>(addon.getRecipes().getBiomeRecipes().stream().sorted().toList());
        findRecipe(r, list, finder);
        return r;
    }

    private void findRecipe(CompletableFuture<Set<GreenhouseResult>> r, List<BiomeRecipe> list,
            GreenhouseFinder finder) {
        if (list.isEmpty()) {
            r.complete(Collections.singleton(GreenhouseResult.FAIL_NO_RECIPE_FOUND));
            return;
        }
        BiomeRecipe br = list.get(0);
        list.remove(0);
        br.checkRecipe(finder.getGh()).thenAccept(results -> {
            if (results.isEmpty()) {
                r.complete(Collections.singleton(GreenhouseResult.SUCCESS));
            } else {
                findRecipe(r, list, finder);
            }
        });
    }

    /**
     * Checks to see if the greenhouse meets the designated recipe and returns the result
     * @param finder - finder object
     * @param greenhouseRecipe - recipe requested
     * @param resultSet - result set from finder
     * @return Greenhouse result
     */
    CompletableFuture<GhResult> checkRecipe(GreenhouseFinder finder, BiomeRecipe greenhouseRecipe, Set<GreenhouseResult> resultSet) {
        CompletableFuture<GhResult> r = new CompletableFuture<>();
        greenhouseRecipe.checkRecipe(finder.getGh()).thenAccept(rs -> {
            if (rs.isEmpty()) {
                // Success - set recipe and add to map
                finder.getGh().setBiomeRecipe(greenhouseRecipe);
                resultSet.add(map.addGreenhouse(finder.getGh()));
                activateGreenhouse(finder.getGh());
                handler.saveObjectAsync(finder.getGh());
                rs.addAll(resultSet);
            }
            GhResult recipe = new GhResult().setFinder(finder).setResults(rs);
            r.complete(recipe);
        });
        return r;
    }

    private void activateGreenhouse(Greenhouse gh) {
        Biome ghBiome = gh.getBiomeRecipe().getBiome();
        if (ghBiome == null) {
            addon.logError("Biome recipe error - no such biome for " + gh.getBiomeRecipe().getName());
            return;
        }
        final BoundingBox bb = gh.getBoundingBox();
        for (int x = (int)bb.getMinX(); x < bb.getMaxX(); x+=4) {
            for (int z = (int)bb.getMinZ(); z < bb.getMaxZ(); z+=4) {
                for (int y = (int)bb.getMinY(); y < bb.getMaxY(); y+=4) {
                    Objects.requireNonNull(gh.getWorld()).setBiome(x, y, z, ghBiome);
                }
            }
        }
    }

    /**
     * Result of the greenhouse make effort
     *
     */
    public static class GhResult {
        private Set<GreenhouseResult> results;
        private GreenhouseFinder finder;

        /**
         * @return the results
         */
        public Set<GreenhouseResult> getResults() {
            return results;
        }

        /**
         * @return the finder
         */
        public GreenhouseFinder getFinder() {
            return finder;
        }

        /**
         * @param results the results to set
         */
        GhResult setResults(Set<GreenhouseResult> results) {
            this.results = results;
            return this;
        }

        /**
         * @param finder the finder to set
         */
        GhResult setFinder(GreenhouseFinder finder) {
            this.finder = finder;
            return this;
        }

        /* (non-Javadoc)
         * @see java.lang.Object#toString()
         */
        @Override
        public String toString() {
            return "GhResult [results=" + results + ", finder=" + finder + "]";
        }


    }

    /**
     * @return the ecoMgr
     */
    public EcoSystemManager getEcoMgr() {
        return ecoMgr;
    }

    /**
     * Removes all greenhouses on island
     * @param island - island
     */
    public void removeGreenhouses(Island island) {
        map.getGreenhouses(island).forEach(handler::deleteObject);
        map.removeGreenhouses(island);

    }
}
