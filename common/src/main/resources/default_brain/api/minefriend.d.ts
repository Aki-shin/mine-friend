// Auto-generated TypeScript definitions for MineFriend v3.9.0 (Core Protection + Coroutines + Scene/Horizon Sensor + Unified Recall + Option A Living Mind).
// Pragmatic Perception: near-field (`<= 12m`) `getBlockId`/`getFluidAt`, `NavComputeApi`, and `friend.pos`/`distance` are directly readable without `"occluded"` raycast blocks;
// `scanBlocks`/`scanSurfaceBlocks`/`scanBlockEntities`/`scanDistinctBlocks` filter by `hasExposedFace` (blocks buried ore X-ray while keeping open caves/trees/structures visible);
// `hostile_noticed`, `novel_block_seen`, `item_received`, and `friend_state_changed` use visual LOS to prevent underground cave spam.
// Runs in Rhino 1.7.15 (`Context.VERSION_ES6`) at 20Hz (`behaviors/*.js`, `projects/*.js`, `skills/*.js`, `motor/*.js`), 1Hz (`cognition/*.js`), and on-demand (`queries/*.js`).
//
// 20HZ TICK BUDGET NOTE (<= 28ms per tick for `behaviors/`, `skills/`, `projects/`, `motor/`):
//   Do NOT scan huge 3D regions in a single tick or it will abort (`Tick aborted: JS execution timed out after 28ms`).
//   Time-slice large area scans/work across ticks using cursor/state indices or batch sizes of 24-64 columns/blocks per tick.
//
// IMPORTANT RHINO 1.7.15 ES6 SYNTAX CONSTRAINTS:
//   SUPPORTED: var/let/const, arrow functions, template strings (`...`), destructuring (`const { Status } = require(...)`),
//     AND ES6 GENERATORS (`function*`, `yield`, `yield*`) for linear coroutine tasks in `behaviors/kernel.js`!
//   CAVEAT: Both our `normalizeConstLetOutsideStrings` rewriter AND Rhino 1.7.15 itself break `let` closures inside `for` loops
//     (producing `3,3,3`). Prefer `var` or IIFE/helper functions for loop closures.
//   COROUTINE CAVEAT:
//     - On `replace_queue` / `clear_queue` / `timeoutSec`, `kernel.js` cancels via `gen.throw(coro.CANCEL_SENTINEL)` with a bounded
//       `params.cancelBudgetTicks` (default 60, range 1..100). If you wrap `yield` in `try { ... } catch (e)`, ALWAYS rethrow:
//       `if (coro.isCancel(e)) throw e;`.
//     - On `front=true` enqueue, the previous task is SUSPENDED (generator + per-task `state` preserved) and resumed when the urgent task finishes.
//     - Avoid tail-recursive `yield* f()` (hits interpreter depth 256); use iterative `while` loops instead.
//     - `yield { waitTicks: N }` clamps N to `[1..600]` (still counts against `timeoutSec`; pass `params.stallTimeoutSec` for long waits).
//   NOT SUPPORTED (compile error!): optional chaining (`?.`), nullish coalescing (`??`), object spread (`{...obj}`), ES6 `class`, function default params (`fn(x = 1)`), `async`/`await`.

declare function require(moduleId: string): any;
declare const module: { exports: any };
declare const exports: any;

export type TickStatus = "SUCCESS" | "FAILURE" | "RUNNING" | "IDLE";
export type NavStatus = "ARRIVED" | "MOVING" | "STUCK";
export type DirectionName = "down" | "up" | "north" | "south" | "west" | "east";

export type BTNodeFn = (ctx: BotContext, params?: any) => TickStatus;

export interface CoreBtModule {
  readonly Status: {
    readonly SUCCESS: "SUCCESS";
    readonly FAILURE: "FAILURE";
    readonly RUNNING: "RUNNING";
  };
  selector(name: string, children: BTNodeFn[]): BTNodeFn;
  sequence(name: string, children: BTNodeFn[]): BTNodeFn;
  parallel(name: string, branches: BTNodeFn[]): BTNodeFn;
  when(predicate: (ctx: BotContext, params?: any) => boolean, child: BTNodeFn): BTNodeFn;
  use(moduleName: string, defaultParams?: any): BTNodeFn;
}

export interface RecipeIngredientView {
  readonly count: number;
  readonly choices: string[];
  readonly components?: string[];
}

/**
 * Ranked/deferred personal goal notebook entry. Entries with `when` triggers emit `self_goal_ready`
 * wakeups for the MCP agent; there is no hidden background goal executor.
 */
export interface SelfGoalView {
  readonly id: string;
  readonly title: string;
  readonly priority: string;
  readonly status: string;
  readonly when?: string;
  readonly blockedBy?: string;
}

export interface RecipeInfoView {
  readonly recipeId: string;
  readonly recipeType: string;
  readonly kind: string;
  readonly result: string;
  readonly resultCount: number;
  readonly outputComponents?: string;
  readonly needsTable: boolean;
  readonly ingredients: RecipeIngredientView[];
  readonly rawRecipeJson?: string;
}

/**
 * Optional contract for reusable primitives in `skills/*.js` (auto-discovered by planners & drained by `ctx.queue`).
 */
export interface UniversalSkillModule {
  readonly provides?: string[]; // e.g. ["smelt:*", "minecraft:iron_ingot", "mine_underground:*"]
  canHandle?(ctx: BotContext, goal: any): boolean;
  tick(ctx: BotContext, goal: any): TickStatus;
}

export interface LookHitView {
  readonly hit: boolean;
  readonly kind: "block" | "entity" | "miss" | "none";
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly face: DirectionName;
  readonly id: string;
  readonly entityId: number;
  readonly distance: number;
}

export interface FriendTelemetryView {
  readonly distanceMoved15s: number;
  readonly handSwings15s: number;
  readonly blocksBroken15s: number;
  readonly blocksPlaced15s: number;
  readonly hurtEvents15s: number;
  readonly usingContainer: boolean;
  readonly lastChangedBlockId: string;
  readonly mainHandId: string;
  readonly offHandId: string;
  readonly crouching: boolean;
  readonly sprinting: boolean;
  readonly secondsTracked: number;
}

export interface WaypointView {
  readonly x: number;
  readonly y: number;
  readonly z: number;
}

export interface PathResultView {
  readonly complete: boolean;
  readonly partial: boolean;
  readonly timedOut: boolean;
  readonly finalDistToGoal: number;
  readonly waypoints: WaypointView[];
}

export interface StatusEffectView {
  readonly id: string;
  readonly amplifier: number;
  readonly durationTicks: number;
  readonly beneficial: boolean;
  readonly harmful: boolean;
}

export interface LastDamageView {
  readonly damageType: string;
  readonly msgId: string;
  readonly amount: number;
  readonly attackerType: string;
  readonly attackerId: number;
  readonly attackerName: string;
  readonly attackerX: number;
  readonly attackerY: number;
  readonly attackerZ: number;
  readonly attackerDistance: number;
  readonly blockAtFeet: string;
  readonly blockBelow: string;
  readonly inLava: boolean;
  readonly onFire: boolean;
  readonly ageMs: number;
}

export interface FluidView {
  readonly id: string;
  readonly empty: boolean;
  readonly isSource: boolean;
  readonly level: number;
  readonly amount: number;
  readonly isWater: boolean;
  readonly isLava: boolean;
}

export interface SoundEventView {
  readonly soundId: string;
  readonly source: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly distance: number;
  readonly volume: number;
  readonly pitch: number;
  readonly ageMs: number;
}

export interface MerchantOfferView {
  readonly index: number;
  readonly costAId: string;
  readonly costACount: number;
  readonly costAName: string;
  readonly costAComponentsJson: string;
  readonly costBId: string;
  readonly costBCount: number;
  readonly costBName: string;
  readonly costBComponentsJson: string;
  readonly resultId: string;
  readonly resultCount: number;
  readonly resultDisplayName: string;
  readonly resultComponentsJson: string;
  readonly uses: number;
  readonly maxUses: number;
  readonly outOfStock: boolean;
  readonly xp: number;
}

export interface BlockTarget {
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly id: string;
  readonly distance: number;
  readonly destroySpeed: number;
}

export interface EntityView {
  readonly id: number;
  readonly type: string;
  readonly category: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly vx: number;
  readonly vy: number;
  readonly vz: number;
  readonly bbWidth: number;
  readonly bbHeight: number;
  readonly distance: number;
  readonly health: number;
  readonly maxHealth: number;
  readonly visible: boolean;
  readonly isMonster: boolean;
  readonly isHostile: boolean;
  readonly isAnimal: boolean;
  readonly isItem: boolean;
  readonly isProjectile: boolean;
  readonly isVehicle: boolean;
  readonly isLiving: boolean;
  readonly isOnFire: boolean;
  readonly isSneaking: boolean;
  readonly isSprinting: boolean;
  readonly isAggressive: boolean;
  readonly isTamed: boolean;
  readonly isPassenger: boolean;
  readonly vehicleId: number;
  readonly mainHandId: string;
  readonly offHandId: string;
  readonly yaw: number;
  readonly pitch: number;
  readonly pose: string;
  readonly entityTags: string[];
  readonly itemId: string;
  readonly itemCount: number;
  readonly isCreeper: boolean;
  readonly creeperSwell: number;
}

export interface SlotView {
  readonly slot: number;
  readonly id: string;
  readonly count: number;
  readonly maxCount: number;
  readonly damage: number;
  readonly maxDamage: number;
  readonly durabilityLeft: number;
  readonly nutrition: number;
  readonly saturation: number;
  readonly hasHarmfulEffect: boolean;
  readonly attackDamage: number;
  readonly attackSpeed: number;
  readonly armorValue: number;
  readonly armorToughness: number;
  readonly armorSlot: "" | "head" | "chest" | "legs" | "feet";
  readonly useAction: string;
  readonly useDuration: number;
  readonly isProjectileWeapon: boolean;
  readonly hasBlockEntity: boolean;
  readonly isFallingBlock: boolean;
  readonly isFullSolidBlock: boolean;
  readonly isBlock: boolean;
  readonly isFood: boolean;
  readonly tags: string[];
  readonly enchantments: string[];
  readonly componentsJson: string;
  hasTag(tagId: string): boolean;
}

export interface ContainerSlotLayoutView {
  readonly slot: number;
  readonly isPlayerInventory: boolean;
  readonly empty: boolean;
  readonly itemId: string;
  readonly count: number;
  readonly maxStackSize: number;
  readonly active: boolean;
  readonly fake: boolean;
  readonly x: number;
  readonly y: number;
  readonly containerSlot: number;
  readonly slotClass: string;
  readonly mayPickup: boolean;
  readonly mayPlace: boolean;
}

export interface SupportHitView {
  readonly sx: number;
  readonly sy: number;
  readonly sz: number;
  readonly face: DirectionName;
  readonly hx: number;
  readonly hy: number;
  readonly hz: number;
  readonly interactable: boolean;
}

export interface QueuedTaskView {
  readonly id: string;
  readonly module: string;
  /** Optional parameters passed to `tick(ctx, params)`; supports `stallTimeoutSec` (5-300) to override the 20s/35s `action_stalled` watchdog for slow or DataSlot-only container tasks. */
  readonly params: any;
  readonly label: string;
  readonly priority: string;
  readonly source: "self" | "friend" | "system";
  readonly interruptible: boolean;
  readonly enqueuedAtMs: number;
}

export interface TaskQueueReadOnlyApi {
  peek(): QueuedTaskView | null;
  list(): QueuedTaskView[];
  size(): number;
}

export interface TaskQueueApi extends TaskQueueReadOnlyApi {
  completeCurrent(outcome?: any): boolean;
  failCurrent(reason?: string): boolean;
  push(task: { id?: string; module: string; params?: any; label?: string; priority?: string; source?: "self" | "friend" | "system"; interruptible?: boolean; front?: boolean }): boolean;
}

export interface MotorNavigatorApi {
  stop(ctx: BotContext): void;
  swimUp(ctx: BotContext): void;
  pathTo(ctx: BotContext, gx: number, gy: number, gz: number, sprint?: boolean, stopDist?: number): boolean;
  pathToStatus(ctx: BotContext, gx: number, gy: number, gz: number, sprint?: boolean, stopDist?: number): NavStatus;
  isStuck(): boolean;
  resetStuck(): void;
  toward(ctx: BotContext, tx: number, ty: number, tz: number, sprint?: boolean): void;
  awayFrom(ctx: BotContext, tx: number, ty: number, tz: number, sprint?: boolean): void;
  orbit(ctx: BotContext, cx: number, cy: number, cz: number, desiredRadius: number, fast?: boolean): void;
  lookAtFriend(ctx: BotContext, degPerTick?: number): void;
}

export interface MotorPlaceApi {
  isReplaceableId(id: string): boolean;
  isInteractableId(id: string): boolean;
  findSupportFace(ctx: BotContext, x: number, y: number, z: number): SupportHitView | null;
  placeAt(ctx: BotContext, x: number, y: number, z: number, itemFilter?: string): boolean;
  pillarStep(ctx: BotContext, itemFilter?: string): "PLACED" | "JUMPING" | "NO_BLOCKS";
  mineAt(ctx: BotContext, x: number, y: number, z: number): boolean;
  placeTorchIfDark(ctx: BotContext, minLight?: number): boolean;
}

export interface MotorCombatApi {
  nearestThreat(ctx: BotContext, maxDist?: number, requireLos?: boolean, typeFilter?: string | null): EntityView | null;
  lookAtEntity(ctx: BotContext, target: EntityView | null, degPerTick?: number): void;
  aimBallistic(ctx: BotContext, target: EntityView | null, arrowVelocity?: number, gravity?: number): void;
  attackTarget(ctx: BotContext, target: EntityView | null): boolean;
  meleeEngage(ctx: BotContext, target: EntityView | null, opts?: { preferAxe?: boolean }): boolean;
  rangedStrafe(ctx: BotContext, target: EntityView | null, opts?: { arrowVelocity?: number; orbitDist?: number; drawTicks?: number }): boolean;
}

export interface MotorInventoryApi {
  countItem(ctx: BotContext, idOrSubstr: string): number;
  hasItem(ctx: BotContext, idOrSubstr: string): boolean;
  equipItem(ctx: BotContext, idOrSubstr: string): boolean;
  equipBestFood(ctx: BotContext, allowEmergencyFood?: boolean): boolean;
  equipRangedWithAmmo(ctx: BotContext): boolean;
  equipBestMelee(ctx: BotContext, preferAxe?: boolean): boolean;
  equipBestToolFor(ctx: BotContext, x: number, y: number, z: number, minDurabilityReserve?: number): boolean;
  equipShieldOffhand(ctx: BotContext): boolean;
  equipAnyPlaceableBlock(ctx: BotContext, preferredFilter?: string): boolean;
  craft(ctx: BotContext, outputOrRecipeSubstr: string, times?: number): number;
  transferContainerItems(ctx: BotContext, itemFilter: string, toContainer: boolean): number;
}

export interface MoveFacadeApi {
  stop(): void;
  swimUp(): void;
  pathTo(x: number, y: number, z: number, sprint?: boolean, stopDist?: number): boolean;
  pathToStatus(x: number, y: number, z: number, sprint?: boolean, stopDist?: number): NavStatus;
  isStuck(): boolean;
  resetStuck(): void;
  toward(x: number, y: number, z: number, sprint?: boolean): void;
  awayFrom(x: number, y: number, z: number, sprint?: boolean): void;
  orbit(cx: number, cy: number, cz: number, r: number, fast?: boolean): void;
}

export interface LookFacadeApi {
  at(x: number, y: number, z: number, deg?: number): void;
  atEntity(target: EntityView | null, deg?: number): void;
  atFriend(deg?: number): void;
  aimProjectile(target: EntityView | null, vel?: number, grav?: number): void;
}

export interface HandsFacadeApi {
  holdUse(): void;
  releaseUse(): void;
  attack(target: EntityView | null): boolean;
  mineBlock(x: number, y: number, z: number): boolean;
  interactBlock(x: number, y: number, z: number): boolean;
  gesture(name: string): void;
  say(msg: string): void;
}

export interface InventoryFacadeApi {
  hasItem(filter: string): boolean;
  countItem(filter: string): number;
  equipItem(filter: string): boolean;
  equipBestFood(): boolean;
  equipRangedWithAmmo(): boolean;
  equipBestMeleeWeapon(): boolean;
  equipBestToolFor(x: number, y: number, z: number): boolean;
  equipShieldOffhand(): boolean;
}

export interface ThreatsFacadeApi {
  nearest(maxDist?: number): EntityView | null;
  nearestVisible(maxDist?: number): EntityView | null;
  byType(sub: string, maxDist?: number): EntityView | null;
}

export interface WorldFacadeApi {
  readonly dayTime: number;
  readonly night: boolean;
  readonly blockLight: number;
  getBlockId(x: number, y: number, z: number): string;
  getRecipesFor(itemId: string): RecipeInfoView[];
  findNearestBlock(sub: string, radius?: number): BlockTarget | null;
  findDroppedItem(maxDist?: number): EntityView | null;
}

export interface PlayerView {
  readonly name: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly distance: number;
  readonly health: number;
  readonly mainHand: string;
  readonly crouching: boolean;
  readonly flying: boolean;
  readonly sleeping: boolean;
  readonly visible: boolean;
}

export interface PeerView {
  readonly key: string;
  readonly name: string;
  readonly dimension: string;
  readonly sameDimension: boolean;
  readonly alive: boolean;
  readonly sleeping: boolean;
  readonly distance: number;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly health: number;
  readonly maxHealth: number;
  readonly food: number;
  readonly activeBehavior: string;
  readonly activeBranch: string;
  readonly activeGoal: string;
  readonly mainHandId: string;
}

export interface PeersReadOnlyApi {
  list(): PeerView[];
  get(nameOrKey: string): PeerView | null;
}

export interface PeersApi extends PeersReadOnlyApi {
  sendMessage(toNameOrKey: string, text: string, payload?: any): boolean;
}

export interface ActionTelemetryView {
  readonly blocks_broken_total: Record<string, number>;
  readonly blocks_placed_total: Record<string, number>;
  readonly recent_notable_placements: Array<{ id: string; x: number; y: number; z: number; timestampMs: number }>;
  readonly total_path_distance?: number;
  readonly jump_events?: number;
  readonly water_ticks?: number;
  readonly air_ticks?: number;
  readonly active_task_age_sec?: number;
}

export interface BotContext {
  readonly self: {
    readonly x: number;
    readonly y: number;
    readonly z: number;
    readonly eyeY: number;
    readonly bbMinY: number;
    readonly vx: number;
    readonly vy: number;
    readonly vz: number;
    readonly yaw: number;
    readonly pitch: number;
    readonly health: number;
    readonly maxHealth: number;
    readonly food: number;
    readonly saturation: number;
    readonly inWater: boolean;
    readonly underWater: boolean;
    readonly inLava: boolean;
    readonly onFire: boolean;
    readonly remainingFireTicks: number;
    readonly airSupply: number;
    readonly maxAirSupply: number;
    readonly ticksFrozen: number;
    readonly fullyFrozen: boolean;
    readonly fallDistance: number;
    readonly blocking: boolean;
    readonly passenger: boolean;
    readonly vehicleId: number;
    readonly vehicleType: string;
    readonly swimming: boolean;
    readonly fallFlying: boolean;
    readonly inPowderSnow: boolean;
    readonly xpLevel: number;
    readonly xpProgress: number;
    readonly armorValue: number;
    readonly absorption: number;
    getActiveEffects(): StatusEffectView[];
    getLastDamage(): LastDamageView | null;
    raycastLook(maxDist: number, includeFluids?: boolean): LookHitView;
    readonly onGround: boolean;
    readonly gameMode: string;
    readonly creative: boolean;
    readonly flying: boolean;
    readonly invulnerable: boolean;
    readonly heightAboveGround: number;
    readonly blockInteractionRange: number;
    readonly entityInteractionRange: number;
    getGameMode(): string;
    isCreative(): boolean;
    mayFly(): boolean;
    isFlying(): boolean;
    isInvulnerable(): boolean;
    getHeightAboveGround(): number;
    getBlockInteractionRange(): number;
    getEntityInteractionRange(): number;
    readonly sleeping: boolean;
    readonly timeSinceRest: number;
    readonly hasRespawnBed: boolean;
    readonly respawnX: number;
    readonly respawnY: number;
    readonly respawnZ: number;
    readonly hurtTime: number;
    readonly usingItem: boolean;
    readonly itemUseTicks: number;
    readonly attackCharge: number;
    /** Incremental server-side block breaking progress in `[0..1]` (`0` when not actively mining or in standalone client mode). */
    readonly miningProgress: number;
    readonly selectedSlot: number;
    readonly mainHandId: string;
    readonly offHandId: string;
    readonly dimension: string;
    readonly biome: string;
    readonly openContainerClass: string;
    readonly externalContainerOpen: boolean;
    readonly activeBehavior: string;
    readonly activeBranch: string;
    /** True when the active branch is explicitly passive (e.g. `kernel/idle` or `behaviors/kernel` `params.fallback`). */
    readonly passiveBranch: boolean;
    readonly lastActivityAgeSec: number;
  };
  readonly friend: {
    readonly present: boolean;
    readonly sameDimension: boolean;
    readonly visible: boolean;
    readonly alive: boolean;
    readonly flying: boolean;
    readonly fallFlying: boolean;
    readonly onGround: boolean;
    readonly onClimbable: boolean;
    readonly heightAboveGround: number;
    readonly inWater: boolean;
    readonly underWater: boolean;
    readonly sleeping: boolean;
    readonly passenger: boolean;
    readonly vehicleType: string;
    readonly armorValue: number;
    readonly name: string;
    readonly x: number;
    readonly y: number;
    readonly z: number;
    readonly vx: number;
    readonly vy: number;
    readonly vz: number;
    readonly yaw: number;
    readonly pitch: number;
    readonly distance: number;
    readonly health: number;
    readonly crouching: boolean;
    readonly sprinting: boolean;
    readonly underAttack: boolean;
    readonly mainHandId: string;
    readonly offHandId: string;
    raycastLook(maxDist: number, includeFluids?: boolean): LookHitView;
    getRecentTelemetry(): FriendTelemetryView | null;
  };
  readonly peers: PeersApi;
  readonly queue: TaskQueueApi;
  readonly raw: {
    setControls(forward: number, left: number, jump: boolean, sneak: boolean, sprint: boolean): void;
    clearControls(): void;
    setRotation(yaw: number, pitch: number, maxDegPerTick: number): void;
    lookAt(x: number, y: number, z: number, maxDegPerTick: number): void;
    swing(hand: "main" | "off"): void;
    startUse(hand: "main" | "off"): void;
    releaseUse(): void;
    useItemOnce(hand: "main" | "off"): boolean;
    attackEntity(entityId: number): boolean;
    interactEntity(entityId: number, hand: "main" | "off", sneak?: boolean): boolean;
    /** Advances mining on the target block face for 1 tick using multi-face `VoxelShape`-aware LOS. Returns `true` ONLY on the tick the block breaks (or if already air); returns `false` on intermediate mining ticks as well as out-of-reach/occluded/unbreakable attempts — inspect `ctx.self.miningProgress` (`0..1`) to distinguish active mining from blocked targets. */
    mineBlockFace(x: number, y: number, z: number, face: DirectionName): boolean;
    abortMine(): void;
    interactBlockFace(x: number, y: number, z: number, face: DirectionName, hitX: number, hitY: number, hitZ: number, hand: "main" | "off", insideBlock: boolean): boolean;
    placeBlockFace(x: number, y: number, z: number, face: DirectionName, hitX: number, hitY: number, hitZ: number, hand: "main" | "off", insideBlock: boolean): boolean;
    dropSelected(fullStack: boolean): boolean;
    selectHotbar(slot: number): boolean;
    swapSlots(fromInventorySlot: number, toHotbarOrOffhand: number): boolean;
    swapOffhand(): boolean;
    dismount(): void;
    startFallFlying(): boolean;
    stopFallFlying(): void;
    /** Toggle creative/modded flight when ctx.self.mayFly() is true. */
    setFlying(flying: boolean): boolean;
    /** Server-side Creative-only palette setter (slots 0..40, optional 1.21.1 DataComponentPatch JSON). Returns false in Survival or for blocked operator items. */
    creativeSetSlot(slot: number, itemId: string, count: number, componentsJson?: string): boolean;
    setSwimming(swimming: boolean): void;
    clickContainerSlot(slotIndex: number, mouseButton: number, clickMode: "pickup" | "quick_move" | "swap" | "clone" | "throw" | "quick_craft" | "pickup_all"): boolean;
    clickMenuButton(buttonId: number): boolean;
    selectMerchantTrade(tradeIndex: number): boolean;
    setAnvilItemName(name: string): boolean;
    closeContainer(): void;
    craftSimple(outputOrRecipeSubstr: string, times: number): number;
    craftRecipe(exactRecipeId: string, times: number): number;
    wakeUp(): void;
    gesture(name: string): void;
    say(chatMessage: string): void;
  };
  readonly nav: {
    setExtraHazards(patterns: string[]): void;
    getExtraHazards(): string[];
    computePath(gx: number, gy: number, gz: number, maxNodes: number, acceptDist: number): WaypointView[];
    computePathEx(gx: number, gy: number, gz: number, maxNodes: number, acceptDist: number, allowWater: boolean, allowDoors: boolean, avoidHazards: boolean, maxDrop: number, allowPartial: boolean): PathResultView;
    canStandAt(x: number, y: number, z: number): boolean;
    isPassable(x: number, y: number, z: number): boolean;
    isSolidSupport(x: number, y: number, z: number): boolean;
    isHazard(x: number, y: number, z: number): boolean;
  };
  readonly sensors: {
    readonly dayTime: number;
    readonly gameTime: number;
    readonly night: boolean;
    readonly raining: boolean;
    readonly thundering: boolean;
    getGameTime(): number;
    hasSkyLight(): boolean;
    hasFixedTime(): boolean;
    hasCeiling(): boolean;
    isRaining(): boolean;
    isRainingAt(x: number, y: number, z: number): boolean;
    isThundering(): boolean;
    isLoaded(x: number, z: number): boolean;
    /** Returns the standable feet Y coordinate directly above the highest solid non-leaf block at (x, z). */
    getSurfaceY(x: number, z: number): number;
    getBiomeAt(x: number, y: number, z: number): string;
    getBlockLight(x: number, y: number, z: number): number;
    getSkyLight(x: number, y: number, z: number): number;
    /** Returns block registry ID (directly within `<= 12m`; `"occluded"` / `"unloaded"` if unexposed or unloaded farther away). */
    getBlockId(x: number, y: number, z: number): string;
    getFluidAt(x: number, y: number, z: number): FluidView;
    getBlockStatePropsJson(x: number, y: number, z: number): string;
    getBlockTextJson(x: number, y: number, z: number): string;
    getRecentSounds(maxAgeMs: number, maxDist: number): SoundEventView[];
    isBlockOpen(x: number, y: number, z: number): boolean;
    /** True when the block has an empty collision shape (air, open fence gate, open door/trapdoor, tall grass, signs). False for closed gates, fences, walls, and solids. */
    isBlockPassable(x: number, y: number, z: number): boolean;
    /** Exact destroy progress per 20Hz tick with current main-hand tool, enchantments, effects, and water/air state (1.0 air, 0.0 occluded/unbreakable). */
    getDestroyProgressPerTick(x: number, y: number, z: number): number;
    /** Estimated 20Hz ticks to break `(x, y, z)` with current main-hand tool and physics state (0 air, -1 occluded/unloaded/unbreakable). */
    estimateMineTicks(x: number, y: number, z: number): number;
    /** Bounded 3D VoxelShape walking/stepping BFS verifying spatial enclosure integrity. Returns JSON `{ enclosed, escaped, timed_out, visited_cells, bounds: { min, max }, leak_cells, leak_blocks }` (flagging open gates/doors in `leak_blocks`). */
    checkEnclosureJson(startX: number, startY: number, startZ: number, maxRadius: number, maxCells: number, entityHeight: number): string;
    canBeReplaced(x: number, y: number, z: number): boolean;
    isFullSolid(x: number, y: number, z: number): boolean;
    isClimbable(x: number, y: number, z: number): boolean;
    hasBlockEntity(x: number, y: number, z: number): boolean;
    isBedSafeInDimension(): boolean;
    isBedOccupied(x: number, y: number, z: number): boolean;
    getBlockTags(x: number, y: number, z: number): string[];
    hasBlockTag(x: number, y: number, z: number, tagId: string): boolean;
    /** Exposed-face block scan (uses `hasExposedFace`, supports comma-separated substrings and `#tag` entries; use `scanVisibleBlocks` for strict visual LOS). */
    scanBlocks(filterSubstrOrTag: string, radius: number, verticalRange: number, maxResults: number): BlockTarget[];
    /** Surface heightmap exposed-face block scan (uses `hasExposedFace`, max radius 48; use `scanVisibleBlocks` for strict visual LOS). */
    scanSurfaceBlocks(filterSubstrOrTag: string, radius: number, maxResults: number): BlockTarget[];
    scanBlocksByTag(tagId: string, radius: number, verticalRange: number, maxResults: number): BlockTarget[];
    scanSurfaceBlocksByTag(tagId: string, radius: number, maxResults: number): BlockTarget[];
    /** Checks visual line-of-sight (`ClipContext.Block.VISUAL`, passing glass) with lava occlusion checks. */
    hasBlockLos(x: number, y: number, z: number): boolean;
    /** Honest line-of-sight block scan (exposed face + `minLight` + `hasBlockLos` + 600ms cache; supports CSV substrings & `#tag`). */
    scanVisibleBlocks(filterSubstrOrTag: string, radius: number, verticalRange: number, maxResults: number, minLight?: number): BlockTarget[];
    /** Returns JSON `{ type, synced_nbt }` if within 16m and visible (or interacted within 5s), else `"{}"`. */
    getBlockEntityNbtJson(x: number, y: number, z: number): string;
    /** Returns JSON capabilities topology (`item_handler` slot count, `fluid_handler` tanks, `energy_storage`) if within 16m & visible, else `"{}"`. */
    getBlockCapabilitiesJson(x: number, y: number, z: number): string;
    scanBlockEntities(radius: number, verticalRange: number, maxResults: number): BlockTarget[];
    /** Returns JSON array `Array<{ id: string; count: number; nearest: { x, y, z }; dist: number; hasBlockEntity: boolean }>` of visible exposed blocks. */
    scanDistinctBlocks(radius: number, verticalRange: number, maxResults: number): string;
    /** True when the immediately preceding visible/distinct/block-entity scan on this bridge truncated results due to `maxResults` or time budget. */
    wasLastScanTruncated(): boolean;
    /** Scans nearby entities within visual LOS (beyond 1.2m tactile range; supports categories, substrings, or `#tag`). */
    scanEntities(filterOrCategory: string, maxDist: number, requireLos: boolean, maxResults: number): EntityView[];
    getInventorySlots(): SlotView[];
    getContainerSlots(): SlotView[];
    /** Returns slot layout with `mayPlace` probed against `probeItemId` (if provided), carried stack, up to 36 distinct inventory items, or `minecraft:stone` solely when inventory is empty. */
    getContainerSlotLayout(probeItemId?: string): ContainerSlotLayoutView[];
    canPlaceItemId(containerSlotIndex: number, itemId: string): boolean;
    /** Returns compact JSON array of recent real human player actions witnessed at capture time (`<=30s`, `<=24m`); always valid JSON (`"[]"` when empty). */
    getRecentPlayerActionsJson(maxAgeSec: number, maxDist: number): string;
    canPlaceInContainerSlot(containerSlotIndex: number, playerInvSlot: number): boolean;
    getContainerSize(): number;
    getContainerType(): string;
    getContainerCarried(): SlotView | null;
    getContainerData(): number[];
    getMerchantOffers(): MerchantOfferView[];
    getItemCooldown(itemIdOrSubstr: string): number;
    getDestroySpeed(invSlot: number, x: number, y: number, z: number): number;
    canHarvestWith(invSlot: number, x: number, y: number, z: number): boolean;
    canHarvestBlock(x: number, y: number, z: number): boolean;
    canAttackBlockWith(invSlot: number, x: number, y: number, z: number): boolean;
    canBreakWithHeldItem(x: number, y: number, z: number): boolean;
    /** Returns destroy progress per 20Hz tick (0.0..1.0, NOT raw tool speed multiplier >1). Returns 1.0 for Creative breakable blocks, 0.0 for restricted/sword-in-creative. */
    getEffectiveDestroySpeed(invSlot: number, x: number, y: number, z: number): number;
    hasAmmoForWeapon(weaponSlot: number): boolean;
    getRecipeEpoch(): number;
    getRecipesForJson(itemIdOrSubstr: string): string;
    getRecipesUsingJson(itemIdOrSubstr: string, maxResults: number): string;
    getRecipesByTypeJson(recipeTypeFilter: string, query: string, maxResults: number): string;
    getRecipesByFilterJson(query: string, mode: string, recipeTypeFilter: string, maxResults: number): string;
    /** Returns up to 8 visible real non-companion human players within maxDist (clamped 1..48m, default 32m). Strict visual LOS enforced. */
    getNearbyPlayers(maxDist?: number): PlayerView[];
  };
  readonly recipes: {
    getFor(itemIdOrSubstr: string): RecipeInfoView[];
    using(itemIdOrSubstr: string, maxResults?: number): RecipeInfoView[];
    byType(recipeTypeFilter: string, query?: string, maxResults?: number): RecipeInfoView[];
    clearCache(): void;
  };
  /** Read-only access to instance-shared `mod_knowledge.json` discoveries (blocks, items, machines, entities, caveats). */
  readonly knowledge: {
    get(id: string): {
      id: string;
      kind: string;
      summary: string;
      confidence: "verified" | "observed" | "hypothesis";
      tags: string[];
      caveats: string[];
      facts: { [key: string]: any };
      updated_by: string;
      updated_at_ms: number;
    } | null;
    query(q: string, kindOrTagOrLimit?: string | number, limit?: number): Array<{
      id: string;
      kind: string;
      summary: string;
      confidence: "verified" | "observed" | "hypothesis";
      tags: string[];
      caveats: string[];
      facts: { [key: string]: any };
      updated_by: string;
      updated_at_ms: number;
    }>;
  };
  listSkills(): string[];
  listQueries(): string[];
  listCognitionHooks(): string[];
  readonly map: WorldMapApi;
  readonly wm: {
    readonly persona: string;
    readonly intention: any;
    readonly selfGoals: ReadonlyArray<string | SelfGoalView>;
    readonly promises: string[];
    readonly drives: { [key: string]: number };
    readonly mood?: { [key: string]: any };
    readonly relationship?: { [key: string]: any };
    /** Multi-player relationship map (LRU 16 players, primary friend pinned, <=8 keys/512B per player). */
    readonly relationships?: { [playerName: string]: { [key: string]: any } };
    readonly friendState: any;
    readonly scratchpad: { [key: string]: any };
    readonly recalledLtm: string[];
  };
  readonly state: {
    getWm(): any;
    setIntention(obj: any): void;
    patchIntentionStatus(status: string, reason: string): void;
    patchDrives(obj: { [key: string]: number | null }): void;
    patchTemperament(objOrJson: { [key: string]: number | null } | string): void;
    getTemperament(): { [key: string]: number };
    getSeenBlocksTotal(): number;
    getLastNovelBlock(): string;
    getLastNovelBlockAtMs(): number;
    getSkillStatsSummary(): any;
    getTaskSourceHistory(): any;
    setFriendState(obj: any): void;
    patchMood(objOrJson: { [key: string]: any } | string): void;
    /** Patches legacy `WM.relationship` (or `WM.relationships[playerName]` when `playerName` is passed, mirrored with legacy for primary friend). */
    patchRelationship(objOrJson: { [key: string]: any } | string, playerName?: string): void;
    getScratch<T = any>(key: string, fallback?: T): T;
    setScratch(key: string, val: any): void;
    pushStm(kind: string, text: string): void;
    triggerSpatialRecall(hints?: string): any[];
  };
  readonly events: {
    logActivity(message: string): void;
    logPassiveActivity(message: string): void;
    getRepeatedActivity(): { readonly text: string; readonly count: number; readonly ageMs: number };
    clearRepeatedActivity(): void;
    notifyOnce(key: string, summary: string, cooldownSec: number): void;
    publishCognitive(eventType: string, key: string, summary: string, dataObjOrJson: any, cooldownSec: number): boolean;
    reportOutcome(dataObjOrJson: any): void;
    consumeOutcome(maxAgeMs?: number): any | null;
    getActionTelemetry(): ActionTelemetryView;
    hasActiveWaiter(): boolean;
    hadActiveWaiterWithin(windowSec: number): boolean;
  };
  /** Optional `motor/*.js` helpers (null in clean `tabula_rasa` profile until agent writes them or installs a Skill Pack). */
  readonly motor: {
    readonly nav: MotorNavigatorApi | null;
    readonly place: MotorPlaceApi | null;
    readonly combat: MotorCombatApi | null;
    readonly inv: MotorInventoryApi | null;
  };
  /** Optional facade helpers populated when `vanilla-survival` (or a `motor/` pack) is installed; absent/null in clean `tabula_rasa` (use `raw`, `sensors`, `nav`). */
  readonly move?: MoveFacadeApi;
  readonly look?: LookFacadeApi;
  readonly hands?: HandsFacadeApi;
  readonly inventory?: InventoryFacadeApi;
  readonly threats?: ThreatsFacadeApi;
  readonly world?: WorldFacadeApi;
}

export interface WorldZoneView {
  readonly id: string;
  readonly kind: string;
  readonly dimension: string;
  readonly min: [number, number, number];
  readonly max: [number, number, number];
  readonly protected: boolean;
  readonly shared?: boolean;
  readonly entrance?: [number, number, number];
  readonly note: string;
  readonly updatedAtMs: number;
}

export interface WorldContainerView {
  readonly key: string;
  readonly dimension: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly kind: string;
  readonly inspected: boolean;
  readonly shared?: boolean;
  readonly empty: boolean;
  readonly items: { [itemId: string]: number };
  readonly updatedAtMs: number;
}

export interface WorldContainerMatchView {
  readonly key: string;
  readonly dimension: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly kind: string;
  readonly item: string;
  readonly count: number;
  readonly shared?: boolean;
  readonly updatedAtMs: number;
}

export interface WorldPoiView {
  readonly id: string;
  readonly kind: string;
  readonly dimension: string;
  readonly x: number;
  readonly y: number;
  readonly z: number;
  readonly depleted: boolean;
  readonly shared?: boolean;
  readonly note: string;
  readonly meta: { [key: string]: any };
  readonly updatedAtMs: number;
}

export interface WorldMapSummaryView {
  readonly zones: number;
  readonly protected_zones: number;
  readonly containers: number;
  readonly inspected_containers: number;
  readonly pois: number;
  readonly shared_zones?: number;
  readonly shared_containers?: number;
  readonly shared_pois?: number;
}

export interface WorldMapReadOnlyApi {
  isProtected(x: number, y: number, z: number): boolean;
  isProtectedIn(dimension: string, x: number, y: number, z: number): boolean;
  getZones(kind?: string): WorldZoneView[];
  getContainers(kind?: string): WorldContainerView[];
  findItemInContainers(itemSubstr: string): WorldContainerMatchView[];
  getPois(kind?: string, includeDepleted?: boolean): WorldPoiView[];
  getSummary(): WorldMapSummaryView;
}

export interface WorldMapApi extends WorldMapReadOnlyApi {
  upsertZone(zone: {
    id?: string;
    kind?: string;
    dimension?: string;
    min?: [number, number, number];
    max?: [number, number, number];
    x?: number;
    y?: number;
    z?: number;
    radius?: number;
    height?: number;
    protected?: boolean;
    shared?: boolean;
    entrance?: [number, number, number];
    note?: string;
  }): boolean;
  removeZone(id: string): boolean;
  recordContainer(container: {
    x: number;
    y: number;
    z: number;
    dimension?: string;
    kind?: string;
    inspected?: boolean;
    shared?: boolean;
    items?: { [itemId: string]: number };
  }): boolean;
  removeContainer(x: number, y: number, z: number, dimension?: string): boolean;
  upsertPoi(poi: {
    id?: string;
    kind?: string;
    dimension?: string;
    x: number;
    y: number;
    z: number;
    note?: string;
    meta?: any;
    depleted?: boolean;
    shared?: boolean;
  }): boolean;
  removePoi(id: string): boolean;
}

export interface QueryContext {
  readonly self: BotContext["self"];
  readonly friend: BotContext["friend"];
  readonly peers: PeersReadOnlyApi;
  readonly queue: TaskQueueReadOnlyApi;
  readonly sensors: BotContext["sensors"];
  readonly nav: BotContext["nav"];
  readonly recipes: {
    getFor(itemIdOrSubstr: string): RecipeInfoView[];
    using(itemIdOrSubstr: string, maxResults?: number): RecipeInfoView[];
    byType(recipeTypeFilter: string, query?: string, maxResults?: number): RecipeInfoView[];
  };
  readonly knowledge: BotContext["knowledge"];
  readonly debug: { get(key: string, fallback?: any): any; dump(): Record<string, any> };
  readonly map: WorldMapReadOnlyApi;
  readonly wm: BotContext["wm"];
  recall(query: string, limit?: number): RecallResultView;
  listSkills(): string[];
  listQueries(): string[];
}

export interface CoreCoroModule {
  readonly CANCEL_SENTINEL: { readonly __mfCancel: true };
  isCancel(err: any): boolean;
  sleepTicks(n: number): Generator<{ waitTicks: number }, void, any>;
  until(predFn: () => boolean, maxTicks?: number): Generator<undefined, boolean, any>;
  runTickModule(mod: any, ctx: BotContext, params?: any, maxTicks?: number): Generator<undefined, "SUCCESS" | "FAILURE", any>;
  retry<T>(genFactory: (attempt: number) => Generator<any, T, any>, maxAttempts?: number, delayTicks?: number): Generator<any, T | "FAILURE", any>;
}

export interface DebugBufferApi {
  get(key: string, fallback?: any): any;
  set(key: string, val: any): void;
  del(key: string): void;
  clear(): void;
  dump(): Record<string, any>;
}

export interface ScratchNamespaceApi {
  get(key: string, fallback?: any): any;
  set(key: string, val: any, ttlSec?: number): void;
  del(key: string): void;
}

export interface RecallResultView {
  readonly ok: boolean;
  readonly query: string;
  readonly total_matched: number;
  readonly count: number;
  readonly truncated?: boolean;
  readonly partial_budget?: boolean;
  readonly results: Array<{
    readonly store: "wm" | "stm" | "ltm" | "diary" | "world_map" | "mod_knowledge" | "skills" | "queries";
    readonly id: string;
    readonly score: number;
    readonly snippet: string;
    readonly meta?: Record<string, any>;
  }>;
}

// v3.9.0 extra APIs available on `ctx`:
//   ctx.state.setScratch(key, val, ttlSec?)   // protected: sys:*, pack:*, cognition_hooks, lm_*; *_dbg/dbg_* route to ctx.debug
//   ctx.state.ns(prefix)                      // returns ScratchNamespaceApi
//   ctx.state.recall(query, limit?)           // zero-disk-I/O 8-store recall (<= 6KB, 2ms soft budget)
//   ctx.debug                                 // non-persisted 32x1KB ring buffer (zero wm.json/wmVersion churn)
//   ctx.sensors.getSceneJson()                // 1s-cached compass scene + 96m horizon (<= 2KB UTF-8)
//   require("core/coro")                      // pure control-flow coroutine helpers (tabula_rasa safe)
