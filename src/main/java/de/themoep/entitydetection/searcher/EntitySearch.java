package de.themoep.entitydetection.searcher;

import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Multimaps;
import com.tcoded.folialib.impl.PlatformScheduler;
import com.tcoded.folialib.wrapper.task.WrappedTask;
import de.themoep.entitydetection.EntityDetection;
import net.md_5.bungee.api.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Copyright 2016 Max Lee (https://github.com/Phoenix616/)
 * <p/>
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the Mozilla Public License as published by
 * the Mozilla Foundation, version 2.
 * <p/>
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * Mozilla Public License v2.0 for more details.
 * <p/>
 * You should have received a copy of the Mozilla Public License v2.0
 * along with this program. If not, see <http://mozilla.org/MPL/2.0/>.
 */
public class EntitySearch implements Consumer<WrappedTask> {
    private final EntityDetection plugin;
    private final PlatformScheduler scheduler;
    private final CommandSender owner;
    private SearchType type = SearchType.CUSTOM;
    private Set<EntityType> searchedEntities = new HashSet<EntityType>();
    private Set<Class<?>> searchedBlockStates = new HashSet<Class<?>>();
    private Set<Material> searchedMaterial = new HashSet<Material>();
    private Set<EntityType> excludedEntities = new HashSet<>();
    private Set<Class<?>> excludedBlockStates = new HashSet<>();
    private Set<Material> excludedMaterial = new HashSet<>();
    private long startTime;
    private volatile boolean running = true;
    private final AtomicBoolean finishing = new AtomicBoolean();
    private WrappedTask timeout;
    // Populated concurrently from multiple region threads on Folia, so both must be thread-safe.
    private Multimap<EntityType, Location> entities = Multimaps.synchronizedMultimap(MultimapBuilder.hashKeys().arrayListValues().build());
    private Map<Material, Multimap<Class, Location>> blockStates = new ConcurrentHashMap<>();
    private String worldName;

    private boolean isWorldGuardRegion = false;
    // Starts at 1: the scheduling task itself counts until every chunk has been queued.
    private final AtomicInteger pending = new AtomicInteger(1);

    public EntitySearch(EntityDetection plugin, CommandSender sender) {
        this.plugin = plugin;
        this.scheduler = plugin.getScheduler();
        owner = sender;
    }

    public PlatformScheduler getScheduler() {
        return scheduler;
    }

    public SearchType getType() {
        return type;
    }

    public void setType(SearchType type) {
        if(getSearchedEntities().size() == 0 && getSearchedBlockStates().size() == 0 && getSearchedMaterial().size() == 0) {
            this.type = type;
        } else {
            this.type = SearchType.CUSTOM;
        }
        Collections.addAll(searchedEntities, type.getEntities());
        Collections.addAll(searchedBlockStates, type.getBlockStates());
    }

    public void addSearchedType(EntityType type) {
        searchedEntities.add(type);
        this.type = SearchType.CUSTOM;
    }

    public void addSearchedBlockState(Class<?> c) {
        searchedBlockStates.add(c);
        this.type = SearchType.CUSTOM;
    }

    public void addSearchedMaterial(Material material) {
        searchedMaterial.add(material);
        this.type = SearchType.CUSTOM;
    }

    public void addExcludedType(EntityType type) {
        excludedEntities.add(type);
    }

    public void addExcludedBlockState(Class<?> c) {
        excludedBlockStates.add(c);
    }

    public void addExcludedMaterial(Material material) {
        excludedMaterial.add(material);
    }

    public Set<EntityType> getSearchedEntities() {
        return searchedEntities;
    }

    public Set<Class<?>> getSearchedBlockStates() {
        return searchedBlockStates;
    }

    public Set<Material> getSearchedMaterial() {
        return searchedMaterial;
    }

    public String getOwner() {
        return owner.getName();
    }

    public long getStartTime() {
        return startTime;
    }

    public boolean isWorldGuardRegion() {
        return this.isWorldGuardRegion;
    }

    public void setWorldGuardRegion(boolean value) {
        this.isWorldGuardRegion = value;
    }

    public void setWorld(String worldName) {
        this.worldName = worldName;
    }

    /**
     * Get the duration since this search started
     * @return The duration in seconds
     */
    public long getDuration() {
        return (System.currentTimeMillis() - getStartTime()) / 1000;
    }

    public void start() {
        startTime = System.currentTimeMillis();
        timeout = scheduler.runLaterAsync(() -> fail(new IllegalStateException("Search timed out after 60 seconds")), 60L, TimeUnit.SECONDS);
        scheduler.runNextTick(task -> {
            try {
                List<World> worlds = new ArrayList<>();
                if (worldName != null) {
                    World world = plugin.getServer().getWorld(worldName);
                    if (world != null) {
                        worlds.add(world);
                    }
                } else {
                    worlds.addAll(plugin.getServer().getWorlds());
                }

                for (World world : worlds) {
                    for (Chunk loaded : world.getLoadedChunks()) {
                        if (!running) {
                            return;
                        }
                        searchChunk(world, loaded.getX(), loaded.getZ());
                    }
                }
            } catch (RuntimeException | LinkageError error) {
                fail(error);
            } finally {
                taskFinished();
            }
        }).exceptionally(error -> {
            fail(error);
            return null;
        });
    }

    /**
     * Queue the search of one chunk on the thread that owns it.
     */
    private void searchChunk(World world, int x, int z) {
        pending.incrementAndGet();
        try {
            scheduler.runAtLocation(new Location(world, x << 4, 0, z << 4), task -> {
                try {
                    if (running && world.isChunkLoaded(x, z)) {
                        collect(world.getChunkAt(x, z));
                    }
                } catch (RuntimeException | LinkageError error) {
                    fail(error);
                } finally {
                    taskFinished();
                }
            }).exceptionally(error -> {
                fail(error);
                return null;
            });
        } catch (RuntimeException | LinkageError error) {
            taskFinished();
            throw error;
        }
    }

    private void collect(Chunk chunk) {
        if (!searchedEntities.isEmpty() && chunk.isEntitiesLoaded()) {
            for (Entity entity : chunk.getEntities()) {
                EntityType entityType = entity.getType();
                if (searchedEntities.contains(entityType) && !excludedEntities.contains(entityType)) {
                    entities.put(entityType, entity.getLocation());
                }
            }
        }
        if (!searchedBlockStates.isEmpty() || !searchedMaterial.isEmpty()) {
            for (BlockState state : chunk.getTileEntities(false)) {
                Material material = state.getType();
                Class<?> stateClass = state.getClass();
                if ((matches(searchedBlockStates, stateClass) || searchedMaterial.contains(material))
                        && !excludedMaterial.contains(material)
                        && !matches(excludedBlockStates, stateClass)) {
                    blockStates.computeIfAbsent(material,
                            k -> Multimaps.synchronizedMultimap(MultimapBuilder.hashKeys().arrayListValues().build()))
                            .put(stateClass, state.getLocation());
                }
            }
        }
    }

    /**
     * Block states are searched by interface (e.g. Chest) while the server returns implementations (e.g. CraftChest).
     */
    private static boolean matches(Set<Class<?>> types, Class<?> actual) {
        for (Class<?> type : types) {
            if (type.isAssignableFrom(actual)) {
                return true;
            }
        }
        return false;
    }

    private void taskFinished() {
        if (pending.decrementAndGet() == 0 && running && finishing.compareAndSet(false, true)) {
            try {
                scheduler.runAsync(this).exceptionally(error -> {
                    fail(error);
                    return null;
                });
            } catch (RuntimeException | LinkageError error) {
                fail(error);
            }
        }
    }

    private void finish() {
        running = false;
        plugin.clearCurrentSearch(this);
        if (timeout != null) {
            timeout.cancel();
        }
    }

    private void notifyOwner(Runnable message) {
        Consumer<WrappedTask> action = ignored -> message.run();
        if (owner instanceof Player) {
            scheduler.runAtEntity((Player) owner, action);
        } else {
            scheduler.runNextTick(action);
        }
    }

    /**
     * End the search after an error or timeout, so that a new one can be started.
     */
    private void fail(Throwable error) {
        synchronized (this) {
            if (!running) {
                return;
            }
            finish();
        }
        plugin.getLogger().log(Level.SEVERE, "Entity search failed; the search lock has been released", error);
        try {
            notifyOwner(() -> owner.sendMessage(ChatColor.RED + "Entity search failed. Check the console; you can start a new search."));
        } catch (RuntimeException | LinkageError notificationError) {
            plugin.getLogger().log(Level.WARNING, "Could not notify search owner", notificationError);
        }
    }

    public boolean isRunning() {
        return running;
    }

    public void stop(String name) {
        finish();
        if(!owner.getName().equals(name)) {
            notifyOwner(() -> owner.sendMessage(ChatColor.YELLOW + name + ChatColor.RED + " stopped your " + getType() + " search after " + getDuration() + "s!"));
        }
    }

    public void accept(WrappedTask task) {
        if (!running) {
            return;
        }
        try {
            SearchResult<?> result = isWorldGuardRegion ? new WGSearchResult(this) : new ChunkSearchResult(this);
            entities.forEach((entityType, location) -> result.add(location, entityType.toString()));
            blockStates.forEach((material, locations) -> locations.forEach((clazz, location) -> result.add(location, material.toString())));
            if (!running) {
                return;
            }

            result.sort();
            notifyOwner(() -> {
                if (!running) {
                    return;
                }
                try {
                    plugin.addResult(result);
                    plugin.send(owner, result);
                } catch (RuntimeException | LinkageError error) {
                    fail(error);
                } finally {
                    finish();
                }
            });
        } catch (RuntimeException | LinkageError error) {
            fail(error);
        }
    }
}
