package dev.minefriend.neoforge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.modded.PlatformCapabilitiesBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * NeoForge 1.21.1 block capability topology inspector (item slot count, fluid tanks, energy meters; never dumps slot contents).
 */
final class NeoForgeCapabilitiesBridge implements PlatformCapabilitiesBridge {

    private static final Direction[] SIDES = new Direction[]{
            null, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
    };

    @Override
    public JsonObject inspectBlockCapabilities(Level level, BlockPos pos) {
        if (level == null || pos == null || !level.isLoaded(pos)) {
            return null;
        }
        JsonObject out = new JsonObject();

        // 1. Item handler (topology only: slot count + exposed sides; never dump ItemStack contents)
        int maxSlots = 0;
        JsonArray itemSides = new JsonArray();
        for (Direction side : SIDES) {
            try {
                IItemHandler ih = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
                if (ih != null) {
                    itemSides.add(side == null ? "unsided" : side.getName());
                    maxSlots = Math.max(maxSlots, Math.max(0, ih.getSlots()));
                }
            } catch (Throwable ignored) {
            }
        }
        if (!itemSides.isEmpty()) {
            JsonObject itemObj = new JsonObject();
            itemObj.addProperty("slots", maxSlots);
            itemObj.add("sides", itemSides);
            out.add("item_handler", itemObj);
        }

        // 2. Fluid handler (keep primary best/largest tank layout + per_side_tanks when faces differ)
        JsonArray bestTanksArr = null;
        int bestTankCount = 0;
        JsonArray fluidSides = new JsonArray();
        JsonObject perSideTanks = new JsonObject();
        java.util.LinkedHashSet<String> distinctSignatures = new java.util.LinkedHashSet<>();
        for (Direction side : SIDES) {
            try {
                IFluidHandler fh = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
                if (fh != null) {
                    String sideName = side == null ? "unsided" : side.getName();
                    fluidSides.add(sideName);
                    int tanks = Math.max(0, Math.min(16, fh.getTanks()));
                    JsonArray tanksArr = new JsonArray();
                    for (int t = 0; t < tanks; t++) {
                        JsonObject to = new JsonObject();
                        to.addProperty("tank", t);
                        to.addProperty("capacity", fh.getTankCapacity(t));
                        FluidStack fs = fh.getFluidInTank(t);
                        if (fs == null || fs.isEmpty()) {
                            to.addProperty("fluid", "minecraft:empty");
                            to.addProperty("amount", 0);
                        } else {
                            var key = BuiltInRegistries.FLUID.getKey(fs.getFluid());
                            to.addProperty("fluid", key != null ? key.toString() : "unknown");
                            to.addProperty("amount", fs.getAmount());
                        }
                        tanksArr.add(to);
                    }
                    perSideTanks.add(sideName, tanksArr);
                    distinctSignatures.add(tanksArr.toString());
                    if (bestTanksArr == null || fh.getTanks() > bestTankCount) {
                        bestTanksArr = tanksArr;
                        bestTankCount = fh.getTanks();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (bestTanksArr != null) {
            JsonObject fluidObj = new JsonObject();
            fluidObj.addProperty("tank_count", bestTankCount);
            fluidObj.add("tanks", bestTanksArr);
            fluidObj.add("sides", fluidSides);
            if (distinctSignatures.size() > 1) {
                fluidObj.add("per_side_tanks", perSideTanks);
            }
            out.add("fluid_handler", fluidObj);
        }

        // 3. Energy storage
        IEnergyStorage bestEnergy = null;
        JsonArray energySides = new JsonArray();
        for (Direction side : SIDES) {
            try {
                IEnergyStorage es = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
                if (es != null) {
                    energySides.add(side == null ? "unsided" : side.getName());
                    if (bestEnergy == null || (es.getMaxEnergyStored() > bestEnergy.getMaxEnergyStored())) {
                        bestEnergy = es;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (bestEnergy != null) {
            JsonObject eObj = new JsonObject();
            eObj.addProperty("stored", bestEnergy.getEnergyStored());
            eObj.addProperty("max", bestEnergy.getMaxEnergyStored());
            eObj.addProperty("can_extract", bestEnergy.canExtract());
            eObj.addProperty("can_receive", bestEnergy.canReceive());
            eObj.add("sides", energySides);
            out.add("energy_storage", eObj);
        }

        return out.isEmpty() ? null : out;
    }
}
