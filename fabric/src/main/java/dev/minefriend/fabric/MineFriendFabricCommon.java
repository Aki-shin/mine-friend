package dev.minefriend.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.Constants;
import dev.minefriend.modded.PlatformCapabilitiesBridge;
import net.fabricmc.api.ModInitializer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;

import java.lang.reflect.Method;
import java.util.Iterator;

/**
 * Fabric common entrypoint registering optional Transfer API & TechReborn Energy topology inspection
 * via cached lazy reflection so vanilla Fabric works cleanly without hard Fabric-API/Reborn dependencies.
 */
public final class MineFriendFabricCommon implements ModInitializer {

    @Override
    public void onInitialize() {
        PlatformCapabilitiesBridge.register(new FabricCapabilitiesBridge());
        Constants.LOG.info("MineFriend (Fabric 1.21.1) common entrypoint loaded.");
    }

    private static final class FabricCapabilitiesBridge implements PlatformCapabilitiesBridge {
        private static final Direction[] SIDES = new Direction[]{
                null, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
        };

        private volatile boolean initialized = false;
        private Object itemLookup;
        private Object fluidLookup;
        private Object energyLookup;
        private Method findMethod;
        private Method iteratorMethod;
        private Method viewAmountMethod;
        private Method viewCapacityMethod;
        private Method viewResourceMethod;
        private Method fluidVariantFluidMethod;
        private Method energyGetAmountMethod;
        private Method energyGetCapacityMethod;
        private Method energySupportsExtractionMethod;
        private Method energySupportsInsertionMethod;

        private synchronized void ensureInit() {
            if (initialized) return;
            initialized = true;
            try {
                Class<?> blockApiLookupCls = Class.forName("net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup");
                findMethod = blockApiLookupCls.getMethod("find", Level.class, BlockPos.class, Object.class);
                try {
                    Class<?> itemStorageCls = Class.forName("net.fabricmc.fabric.api.transfer.v1.item.ItemStorage");
                    itemLookup = itemStorageCls.getField("SIDED").get(null);
                } catch (Throwable ignored) {}
                try {
                    Class<?> fluidStorageCls = Class.forName("net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage");
                    fluidLookup = fluidStorageCls.getField("SIDED").get(null);
                    Class<?> fluidVariantCls = Class.forName("net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant");
                    fluidVariantFluidMethod = fluidVariantCls.getMethod("getFluid");
                } catch (Throwable ignored) {}
                try {
                    Class<?> storageCls = Class.forName("net.fabricmc.fabric.api.transfer.v1.storage.Storage");
                    iteratorMethod = storageCls.getMethod("iterator");
                    Class<?> viewCls = Class.forName("net.fabricmc.fabric.api.transfer.v1.storage.StorageView");
                    viewAmountMethod = viewCls.getMethod("getAmount");
                    viewCapacityMethod = viewCls.getMethod("getCapacity");
                    viewResourceMethod = viewCls.getMethod("getResource");
                } catch (Throwable ignored) {}
                try {
                    Class<?> energyCls = Class.forName("team.reborn.energy.api.EnergyStorage");
                    energyLookup = energyCls.getField("SIDED").get(null);
                    energyGetAmountMethod = energyCls.getMethod("getAmount");
                    energyGetCapacityMethod = energyCls.getMethod("getCapacity");
                    energySupportsExtractionMethod = energyCls.getMethod("supportsExtraction");
                    energySupportsInsertionMethod = energyCls.getMethod("supportsInsertion");
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
                // Fabric API BlockApiLookup not installed
            }
        }

        @Override
        public JsonObject inspectBlockCapabilities(Level level, BlockPos pos) {
            if (level == null || pos == null || !level.isLoaded(pos)) return null;
            ensureInit();
            if (findMethod == null) return null;

            JsonObject out = new JsonObject();

            if (itemLookup != null && iteratorMethod != null) {
                int maxSlots = 0;
                JsonArray itemSides = new JsonArray();
                for (Direction side : SIDES) {
                    try {
                        Object st = findMethod.invoke(itemLookup, level, pos, side);
                        if (st != null) {
                            itemSides.add(side == null ? "unsided" : side.getName());
                            int slots = 0;
                            Object itObj = iteratorMethod.invoke(st);
                            if (itObj instanceof Iterator<?> it) {
                                while (it.hasNext() && slots < 256) {
                                    it.next();
                                    slots++;
                                }
                            }
                            maxSlots = Math.max(maxSlots, slots);
                        }
                    } catch (Throwable ignored) {}
                }
                if (!itemSides.isEmpty()) {
                    JsonObject itemObj = new JsonObject();
                    itemObj.addProperty("slots", maxSlots);
                    itemObj.add("sides", itemSides);
                    out.add("item_handler", itemObj);
                }
            }

            if (fluidLookup != null && iteratorMethod != null && viewAmountMethod != null) {
                JsonArray bestTanksArr = null;
                JsonArray fluidSides = new JsonArray();
                JsonObject perSideTanks = new JsonObject();
                java.util.LinkedHashSet<String> distinctSignatures = new java.util.LinkedHashSet<>();
                for (Direction side : SIDES) {
                    try {
                        Object st = findMethod.invoke(fluidLookup, level, pos, side);
                        if (st != null) {
                            String sideName = side == null ? "unsided" : side.getName();
                            fluidSides.add(sideName);
                            JsonArray tanksArr = new JsonArray();
                            int idx = 0;
                            Object itObj = iteratorMethod.invoke(st);
                            if (itObj instanceof Iterator<?> it) {
                                while (it.hasNext() && idx < 16) {
                                    Object view = it.next();
                                    long amt = ((Number) viewAmountMethod.invoke(view)).longValue();
                                    long cap = ((Number) viewCapacityMethod.invoke(view)).longValue();
                                    String fluidId = "minecraft:empty";
                                    if (amt > 0 && viewResourceMethod != null && fluidVariantFluidMethod != null) {
                                        Object res = viewResourceMethod.invoke(view);
                                        if (res != null) {
                                            Object fl = fluidVariantFluidMethod.invoke(res);
                                            if (fl instanceof net.minecraft.world.level.material.Fluid fluid) {
                                                var k = BuiltInRegistries.FLUID.getKey(fluid);
                                                if (k != null) fluidId = k.toString();
                                            }
                                        }
                                    }
                                    JsonObject to = new JsonObject();
                                    to.addProperty("tank", idx);
                                    to.addProperty("capacity", cap);
                                    to.addProperty("amount", amt);
                                    to.addProperty("fluid", fluidId);
                                    tanksArr.add(to);
                                    idx++;
                                }
                            }
                            perSideTanks.add(sideName, tanksArr);
                            distinctSignatures.add(tanksArr.toString());
                            if (bestTanksArr == null || tanksArr.size() > bestTanksArr.size()) {
                                bestTanksArr = tanksArr;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                if (bestTanksArr != null) {
                    JsonObject fluidObj = new JsonObject();
                    fluidObj.addProperty("tank_count", bestTanksArr.size());
                    fluidObj.add("tanks", bestTanksArr);
                    fluidObj.add("sides", fluidSides);
                    if (distinctSignatures.size() > 1) {
                        fluidObj.add("per_side_tanks", perSideTanks);
                    }
                    out.add("fluid_handler", fluidObj);
                }
            }

            if (energyLookup != null && energyGetAmountMethod != null && energyGetCapacityMethod != null) {
                long bestStored = 0L;
                long bestMax = 0L;
                boolean canExtract = false;
                boolean canReceive = false;
                JsonArray energySides = new JsonArray();
                for (Direction side : SIDES) {
                    try {
                        Object es = findMethod.invoke(energyLookup, level, pos, side);
                        if (es != null) {
                            energySides.add(side == null ? "unsided" : side.getName());
                            long stored = ((Number) energyGetAmountMethod.invoke(es)).longValue();
                            long max = ((Number) energyGetCapacityMethod.invoke(es)).longValue();
                            if (energySides.size() == 1 || max > bestMax) {
                                bestStored = stored;
                                bestMax = max;
                                canExtract = energySupportsExtractionMethod != null
                                        && Boolean.TRUE.equals(energySupportsExtractionMethod.invoke(es));
                                canReceive = energySupportsInsertionMethod != null
                                        && Boolean.TRUE.equals(energySupportsInsertionMethod.invoke(es));
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                if (!energySides.isEmpty()) {
                    JsonObject eObj = new JsonObject();
                    eObj.addProperty("stored", bestStored);
                    eObj.addProperty("max", bestMax);
                    eObj.addProperty("can_extract", canExtract);
                    eObj.addProperty("can_receive", canReceive);
                    eObj.add("sides", energySides);
                    out.add("energy_storage", eObj);
                }
            }

            return out.isEmpty() ? null : out;
        }
    }
}
