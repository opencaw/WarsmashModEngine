package com.etheller.warsmash.networking.authority;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;

import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaFunction;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.compiler.LuaC;
import org.luaj.vm2.lib.BaseLib;
import org.luaj.vm2.lib.Bit32Lib;
import org.luaj.vm2.lib.DebugLib;
import org.luaj.vm2.lib.OneArgFunction;
import org.luaj.vm2.lib.PackageLib;
import org.luaj.vm2.lib.StringLib;
import org.luaj.vm2.lib.TableLib;
import org.luaj.vm2.lib.TwoArgFunction;
import org.luaj.vm2.lib.VarArgFunction;
import org.luaj.vm2.lib.jse.JseMathLib;

import com.badlogic.gdx.utils.JsonValue;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.CTargetType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessWarsmashSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CPlayer;

/** Deterministic, server-only Lua lifecycle for {@code logic.kind=lua-v1}. */
final class WeWarLuaRuntime {
	private static final int MAX_SOURCE_CHARACTERS = 256 * 1024;
	private static final int MAX_HANDLERS = 256;
	private static final int MAX_TIMERS = 4096;
	private static final int MAX_CALLBACKS_PER_TICK = 4096;
	private static final int MAX_API_CALLS_PER_TICK = 16_384;
	private static final int MAX_SPAWNS_PER_TICK = 256;
	private static final int LOAD_INSTRUCTION_LIMIT = 1_000_000;
	private static final int CALLBACK_INSTRUCTION_LIMIT = 200_000;
	private static final long RANDOM_SALT = 0x6a09e667f3bcc909L;

	private final HeadlessWarsmashSimulation runtime;
	private final Queue<HeadlessSimulationEvent> nativeEvents;
	private final Globals globals;
	private final BudgetDebugLib debug;
	private final Random random;
	private final Map<String, List<LuaValue>> handlers = new HashMap<>();
	private final Map<Integer, ScriptTimer> timers = new LinkedHashMap<>();
	private final Queue<DeferredCallback> deferredCallbacks = new ArrayDeque<>();
	private final Map<Integer, Boolean> unitAlive = new HashMap<>();
	private final Set<String> allowedEvents = new HashSet<>();
	private final boolean enabled;
	private int nextTimerId = 1;
	private int handlerCount;
	private int callbacksThisTick;
	private int apiCallsThisTick;
	private int spawnsThisTick;

	static WeWarLuaRuntime create(final JsonValue mapRoot, final HeadlessWarsmashSimulation runtime,
			final long randomSeed, final Queue<HeadlessSimulationEvent> nativeEvents) {
		final JsonValue logic = mapRoot == null ? null : mapRoot.get("logic");
		if ((logic == null) || !"lua-v1".equals(logic.getString("kind", ""))) {
			return new WeWarLuaRuntime(runtime, randomSeed, nativeEvents, null);
		}
		final String source = logic.getString("source", null);
		if ((source == null) || source.trim().isEmpty()) {
			throw new IllegalArgumentException("logic.source is required for lua-v1");
		}
		if (source.length() > MAX_SOURCE_CHARACTERS) {
			throw new IllegalArgumentException("logic.source exceeds the Lua source budget");
		}
		return new WeWarLuaRuntime(runtime, randomSeed, nativeEvents, source);
	}

	private WeWarLuaRuntime(final HeadlessWarsmashSimulation runtime, final long randomSeed,
			final Queue<HeadlessSimulationEvent> nativeEvents, final String source) {
		this.runtime = runtime;
		this.nativeEvents = nativeEvents;
		this.random = new Random(randomSeed ^ RANDOM_SALT);
		for (final HeadlessSimulationEvent.Type type : HeadlessSimulationEvent.Type.values()) {
			this.allowedEvents.add(type.name().toLowerCase(Locale.US));
		}
		this.allowedEvents.add("game_start");
		this.allowedEvents.add("tick");
		this.allowedEvents.add("unit_died");
		this.enabled = source != null;
		if (!this.enabled) {
			this.globals = null;
			this.debug = null;
			return;
		}
		this.globals = createGlobals();
		this.debug = new BudgetDebugLib();
		this.globals.load(this.debug);
		lockDownGlobals(this.globals);
		installApi();
		this.debug.reset(LOAD_INSTRUCTION_LIMIT);
		try {
			this.globals.load(source, "wewar-map.lua").call();
		}
		catch (final Throwable error) {
			throw scriptFailure("loading map script", error);
		}
	}

	void start() {
		if (!this.enabled) {
			this.nativeEvents.clear();
			return;
		}
		resetTickBudgets();
		for (final CUnit unit : this.runtime.getSimulation().getUnits()) {
			this.unitAlive.put(unit.getHandleId(), !unit.isDead());
		}
		dispatch("game_start", eventTable("game_start", this.runtime.getSimulation().getGameTurnTick()));
		drainNativeEvents();
		drainDeferredCallbacks();
	}

	void afterSimulationTick() {
		if (!this.enabled) {
			this.nativeEvents.clear();
			return;
		}
		resetTickBudgets();
		drainNativeEvents();
		detectUnitDeaths();
		drainDeferredCallbacks();
		fireDueTimers();
		drainDeferredCallbacks();
		dispatch("tick", eventTable("tick", this.runtime.getSimulation().getGameTurnTick()));
		drainDeferredCallbacks();
	}

	private Globals createGlobals() {
		final Globals result = new Globals();
		result.load(new BaseLib());
		result.load(new PackageLib());
		result.load(new Bit32Lib());
		result.load(new TableLib());
		result.load(new StringLib());
		result.load(new JseMathLib());
		LuaC.install(result);
		result.set("print", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				final StringBuilder message = new StringBuilder("[map-script]");
				for (int index = 1; index <= args.narg(); index++) {
					message.append(' ').append(args.arg(index).tojstring());
					if (message.length() > 1024) {
						break;
					}
				}
				System.err.println(message.substring(0, Math.min(message.length(), 1024)));
				return LuaValue.NONE;
			}
		});
		return result;
	}

	private void lockDownGlobals(final Globals result) {
		result.set("dofile", LuaValue.NIL);
		result.set("loadfile", LuaValue.NIL);
		result.set("load", LuaValue.NIL);
		result.set("collectgarbage", LuaValue.NIL);
		result.set("require", LuaValue.NIL);
		result.set("package", LuaValue.NIL);
		result.set("io", LuaValue.NIL);
		result.set("os", LuaValue.NIL);
		result.set("debug", LuaValue.NIL);
		result.set("luajava", LuaValue.NIL);
		result.set("java", LuaValue.NIL);
		final LuaValue string = result.get("string");
		if (string.istable()) {
			string.set("dump", LuaValue.NIL);
		}
		final LuaValue math = result.get("math");
		if (math.istable()) {
			math.set("random", LuaValue.NIL);
			math.set("randomseed", LuaValue.NIL);
		}
	}

	private void installApi() {
		final LuaTable api = new LuaTable();
		api.set("on", new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue eventName, final LuaValue callback) {
				consumeApiCall();
				final String name = eventName.checkjstring();
				if (!allowedEvents.contains(name)) {
					throw new LuaError("unsupported event: " + name);
				}
				callback.checkfunction();
				if (++handlerCount > MAX_HANDLERS) {
					throw new LuaError("map handler budget exceeded");
				}
				handlers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(callback);
				return callback;
			}
		});
		api.set("after", timerFunction(false));
		api.set("every", timerFunction(true));
		api.set("cancel", new OneArgFunction() {
			@Override
			public LuaValue call(final LuaValue timerId) {
				consumeApiCall();
				return LuaValue.valueOf(timers.remove(timerId.checkint()) != null);
			}
		});
		api.set("tick", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				return LuaValue.valueOf(runtime.getSimulation().getGameTurnTick());
			}
		});
		api.set("random", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				if (args.narg() == 0) {
					return LuaValue.valueOf(random.nextDouble());
				}
				final int minimum = args.narg() == 1 ? 1 : args.checkint(1);
				final int maximum = args.narg() == 1 ? args.checkint(1) : args.checkint(2);
				if (maximum < minimum) {
					throw new LuaError("random maximum must not be smaller than minimum");
				}
				return LuaValue.valueOf(minimum + random.nextInt((maximum - minimum) + 1));
			}
		});
		api.set("unit", new OneArgFunction() {
			@Override
			public LuaValue call(final LuaValue handleId) {
				consumeApiCall();
				final CUnit unit = runtime.getSimulation().getUnit(handleId.checkint());
				return unit == null ? LuaValue.NIL : unitTable(unit);
			}
		});
		api.set("units", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				final Integer playerIndex = args.isnoneornil(1) ? null : args.checkint(1);
				final LuaTable result = new LuaTable();
				int outputIndex = 1;
				for (final CUnit unit : runtime.getSimulation().getUnits()) {
					if ((playerIndex == null) || (unit.getPlayerIndex() == playerIndex.intValue())) {
						result.set(outputIndex++, unitTable(unit));
					}
				}
				return result;
			}
		});
		api.set("destructables", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				final LuaTable result = new LuaTable();
				int outputIndex = 1;
				for (final CDestructable destructable : runtime.getSimulation().getDestructables()) {
					final LuaTable value = new LuaTable();
					value.set("handle", destructable.getHandleId());
					value.set("x", destructable.getX());
					value.set("y", destructable.getY());
					value.set("life", destructable.getLife());
					value.set("maximum_life", destructable.getMaxLife());
					value.set("dead", LuaValue.valueOf(destructable.isDead()));
					value.set("tree", LuaValue.valueOf(
							destructable.getDestType().getTargetedAs().contains(CTargetType.TREE)));
					result.set(outputIndex++, value);
				}
				return result;
			}
		});
		api.set("ability_handle", new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue unitHandle, final LuaValue rawcode) {
				consumeApiCall();
				return LuaValue.valueOf(runtime.findAbilityHandle(unitHandle.checkint(),
						War3ID.fromString(rawcode.checkjstring())));
			}
		});
		api.set("rawcode", new OneArgFunction() {
			@Override
			public LuaValue call(final LuaValue rawcode) {
				consumeApiCall();
				return LuaValue.valueOf(War3ID.fromString(rawcode.checkjstring()).getValue());
			}
		});
		api.set("move", orderPointFunction("move"));
		api.set("attack_move", orderPointFunction("attack_move"));
		api.set("attack_target", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueAttackTarget(args.checkint(1), args.checkint(2), args.checkint(3),
						args.optboolean(4, false));
				return LuaValue.TRUE;
			}
		});
		api.set("stop", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueStop(args.checkint(1), args.checkint(2), args.optboolean(3, false));
				return LuaValue.TRUE;
			}
		});
		api.set("harvest", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueHarvest(args.checkint(1), args.checkint(2), args.checkint(3),
						args.optboolean(4, false));
				return LuaValue.TRUE;
			}
		});
		api.set("build", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueBuild(args.checkint(1), args.checkint(2), args.checkjstring(3),
						(float) args.checkdouble(4), (float) args.checkdouble(5), args.optboolean(6, false));
				return LuaValue.TRUE;
			}
		});
		api.set("train", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueTrain(args.checkint(1), args.checkint(2), args.checkjstring(3),
						args.optboolean(4, false));
				return LuaValue.TRUE;
			}
		});
		api.set("learn_skill", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.issueLearnSkill(args.checkint(1), args.checkint(2), args.checkjstring(3),
						args.optboolean(4, false));
				return LuaValue.TRUE;
			}
		});
		api.set("order_point", genericOrderFunction("point"));
		api.set("order_target", genericOrderFunction("target"));
		api.set("order_immediate", genericOrderFunction("immediate"));
		api.set("create_unit", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeSpawn();
				final CUnit unit = runtime.createUnit(args.checkjstring(1), args.checkint(2), (float) args.checkdouble(3),
						(float) args.checkdouble(4), (float) args.optdouble(5, 0));
				return unit == null ? LuaValue.NIL : LuaValue.valueOf(unit.getHandleId());
			}
		});
		api.set("create_item", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeSpawn();
				return LuaValue.valueOf(runtime.createItem(args.checkjstring(1), (float) args.checkdouble(2),
						(float) args.checkdouble(3)).getHandleId());
			}
		});
		api.set("create_destructable", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeSpawn();
				return LuaValue.valueOf(runtime.createDestructable(args.checkjstring(1), (float) args.checkdouble(2),
						(float) args.checkdouble(3), (float) args.optdouble(4, 0), (float) args.optdouble(5, 1),
						args.optint(6, 0)).getHandleId());
			}
		});
		api.set("remove_unit", new OneArgFunction() {
			@Override
			public LuaValue call(final LuaValue handleId) {
				consumeApiCall();
				runtime.removeUnit(handleId.checkint());
				return LuaValue.TRUE;
			}
		});
		api.set("set_unit_type", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.setUnitType(args.checkint(1), args.checkjstring(2), args.optboolean(3, true));
				return LuaValue.TRUE;
			}
		});
		api.set("damage", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				return LuaValue.valueOf(runtime.applySpellDamage(args.checkint(1), args.checkint(2),
						(float) args.checkdouble(3)));
			}
		});
		api.set("heal", new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue handleId, final LuaValue amount) {
				consumeApiCall();
				runtime.healUnit(handleId.checkint(), (float) amount.checkdouble());
				return LuaValue.TRUE;
			}
		});
		api.set("effect_unit", new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue handleId, final LuaValue effectPath) {
				consumeApiCall();
				runtime.createEffectOnUnit(handleId.checkint(), effectPath.checkjstring());
				return LuaValue.TRUE;
			}
		});
		api.set("effect_point", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				runtime.createEffectAtPoint(args.checkjstring(1), args.checkjstring(2), (float) args.checkdouble(3),
						(float) args.checkdouble(4), (float) args.optdouble(5, 0), args.optint(6, 0));
				return LuaValue.TRUE;
			}
		});
		api.set("sound", new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue handleId, final LuaValue rawcode) {
				consumeApiCall();
				runtime.playAbilitySound(handleId.checkint(), rawcode.checkjstring());
				return LuaValue.TRUE;
			}
		});
		api.set("projectile", new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				final int sourceHandle = args.checkint(1);
				final int targetHandle = args.checkint(2);
				final LuaValue callback = args.arg(6);
				if (!callback.isnil()) {
					callback.checkfunction();
				}
				runtime.launchAbilityProjectile(sourceHandle, targetHandle, args.checkjstring(3),
						(float) args.checkdouble(4), args.optboolean(5, true), callback.isnil() ? null
								: () -> deferredCallbacks.add(new DeferredCallback(callback,
										LuaValue.varargsOf(new LuaValue[] { LuaValue.valueOf(sourceHandle),
												LuaValue.valueOf(targetHandle) }), "projectile hit")));
				return LuaValue.TRUE;
			}
		});
		api.set("resources", new OneArgFunction() {
			@Override
			public LuaValue call(final LuaValue playerIndex) {
				consumeApiCall();
				final CPlayer player = runtime.getSimulation().getPlayer(playerIndex.checkint());
				final LuaTable value = new LuaTable();
				value.set("gold", player.getGold());
				value.set("lumber", player.getLumber());
				value.set("food_used", player.getFoodUsed());
				value.set("food_cap", player.getFoodCap());
				return value;
			}
		});
		api.set("set_resources", resourceFunction(false));
		api.set("add_resources", resourceFunction(true));
		this.globals.set("wewar", api);
	}

	private LuaValue timerFunction(final boolean repeating) {
		return new TwoArgFunction() {
			@Override
			public LuaValue call(final LuaValue delay, final LuaValue callback) {
				consumeApiCall();
				callback.checkfunction();
				if (timers.size() >= MAX_TIMERS) {
					throw new LuaError("map timer budget exceeded");
				}
				final int delayTicks = delay.checkint();
				if ((delayTicks < 1) || (delayTicks > 100_000_000)) {
					throw new LuaError("timer delay is outside the allowed range");
				}
				final int id = nextTimerId++;
				final int tick = runtime.getSimulation().getGameTurnTick();
				timers.put(id, new ScriptTimer(id, tick + delayTicks, repeating ? delayTicks : 0, callback));
				return LuaValue.valueOf(id);
			}
		};
	}

	private LuaValue orderPointFunction(final String kind) {
		return new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				if ("move".equals(kind)) {
					runtime.issueMove(args.checkint(1), args.checkint(2), (float) args.checkdouble(3),
							(float) args.checkdouble(4), args.optboolean(5, false));
				}
				else {
					runtime.issueAttackMove(args.checkint(1), args.checkint(2), (float) args.checkdouble(3),
							(float) args.checkdouble(4), args.optboolean(5, false));
				}
				return LuaValue.TRUE;
			}
		};
	}

	private LuaValue genericOrderFunction(final String kind) {
		return new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				if ("point".equals(kind)) {
					runtime.issuePointOrder(args.checkint(1), args.checkint(2), args.checkint(3), args.checkint(4),
							(float) args.checkdouble(5), (float) args.checkdouble(6), args.optboolean(7, false));
				}
				else if ("target".equals(kind)) {
					runtime.issueTargetOrder(args.checkint(1), args.checkint(2), args.checkint(3), args.checkint(4),
							args.checkint(5), args.optboolean(6, false));
				}
				else {
					runtime.issueImmediateOrder(args.checkint(1), args.checkint(2), args.checkint(3), args.checkint(4),
							args.optboolean(5, false));
				}
				return LuaValue.TRUE;
			}
		};
	}

	private LuaValue resourceFunction(final boolean add) {
		return new VarArgFunction() {
			@Override
			public Varargs invoke(final Varargs args) {
				consumeApiCall();
				final CPlayer player = runtime.getSimulation().getPlayer(args.checkint(1));
				final int gold = args.checkint(2);
				final int lumber = args.checkint(3);
				if (add) {
					player.addGold(gold);
					player.addLumber(lumber);
				}
				else {
					player.setGold(gold);
					player.setLumber(lumber);
				}
				return LuaValue.TRUE;
			}
		};
	}

	private void drainNativeEvents() {
		HeadlessSimulationEvent event;
		while ((event = this.nativeEvents.poll()) != null) {
			checkCallbackBudget();
			dispatch(event.getType().name().toLowerCase(Locale.US), eventTable(event));
		}
	}

	private void detectUnitDeaths() {
		for (final CUnit unit : this.runtime.getSimulation().getUnits()) {
			final boolean alive = !unit.isDead();
			final Boolean previous = this.unitAlive.put(unit.getHandleId(), alive);
			if ((previous != null) && previous.booleanValue() && !alive) {
				final LuaTable event = eventTable("unit_died", this.runtime.getSimulation().getGameTurnTick());
				event.set("unit_handle", unit.getHandleId());
				event.set("player_index", unit.getPlayerIndex());
				event.set("type_id", unit.getTypeId().asStringValue());
				dispatch("unit_died", event);
			}
		}
	}

	private void fireDueTimers() {
		final int tick = this.runtime.getSimulation().getGameTurnTick();
		final List<ScriptTimer> due = new ArrayList<>();
		for (final ScriptTimer timer : this.timers.values()) {
			if (timer.dueTick <= tick) {
				due.add(timer);
			}
		}
		for (final ScriptTimer timer : due) {
			if (!this.timers.containsKey(timer.id)) {
				continue;
			}
			if (timer.interval == 0) {
				this.timers.remove(timer.id);
			}
			else {
				timer.dueTick = tick + timer.interval;
			}
			checkCallbackBudget();
			invoke(timer.callback, LuaValue.varargsOf(new LuaValue[] { LuaValue.valueOf(timer.id),
					LuaValue.valueOf(tick) }), "timer " + timer.id);
		}
	}

	private void drainDeferredCallbacks() {
		DeferredCallback callback;
		while ((callback = this.deferredCallbacks.poll()) != null) {
			checkCallbackBudget();
			invoke(callback.function, callback.arguments, callback.context);
		}
	}

	private void dispatch(final String eventName, final LuaValue event) {
		final List<LuaValue> registered = this.handlers.get(eventName);
		if ((registered == null) || registered.isEmpty()) {
			return;
		}
		for (final LuaValue callback : new ArrayList<>(registered)) {
			checkCallbackBudget();
			invoke(callback, event, "event " + eventName);
		}
	}

	private void invoke(final LuaValue callback, final Varargs arguments, final String context) {
		this.debug.reset(CALLBACK_INSTRUCTION_LIMIT);
		try {
			callback.invoke(arguments);
		}
		catch (final Throwable error) {
			throw scriptFailure(context, error);
		}
	}

	private LuaTable unitTable(final CUnit unit) {
		final LuaTable result = new LuaTable();
		result.set("handle", unit.getHandleId());
		result.set("type_id", unit.getTypeId().asStringValue());
		result.set("player_index", unit.getPlayerIndex());
		result.set("x", unit.getX());
		result.set("y", unit.getY());
		result.set("z", unit.getFlyHeight());
		result.set("facing", unit.getFacing());
		result.set("life", unit.getLife());
		result.set("maximum_life", unit.getMaximumLife());
		result.set("mana", unit.getMana());
		result.set("maximum_mana", unit.getMaximumMana());
		result.set("speed", unit.getSpeed());
		result.set("acquisition_range", unit.getAcquisitionRange());
		result.set("order_id", unit.getCurrentBehavior() == null ? 0 : unit.getCurrentBehavior().getHighlightOrderId());
		result.set("dead", LuaValue.valueOf(unit.isDead()));
		result.set("hero", LuaValue.valueOf(unit.isHero()));
		if (unit.getHeroData() != null) {
			result.set("hero_level", unit.getHeroData().getHeroLevel());
			result.set("skill_points", unit.getHeroData().getSkillPoints());
		}
		result.set("building", LuaValue.valueOf(unit.isBuilding()));
		return result;
	}

	private LuaTable eventTable(final HeadlessSimulationEvent event) {
		final LuaTable result = eventTable(event.getType().name().toLowerCase(Locale.US), event.getGameTurnTick());
		result.set("sequence_id", LuaValue.valueOf(Long.toUnsignedString(event.getSequenceId())));
		result.set("source_handle", event.getSourceHandleId());
		result.set("target_handle", event.getTargetHandleId());
		result.set("alias", event.getAlias() == null ? LuaValue.NIL : LuaValue.valueOf(event.getAlias().asStringValue()));
		result.set("x", event.getX());
		result.set("y", event.getY());
		result.set("z", event.getZ());
		result.set("speed", event.getSpeed());
		result.set("duration", event.getDuration());
		result.set("detail", event.getDetail());
		return result;
	}

	private LuaTable eventTable(final String type, final int tick) {
		final LuaTable result = new LuaTable();
		result.set("type", type);
		result.set("tick", tick);
		return result;
	}

	private void consumeApiCall() {
		if (++this.apiCallsThisTick > MAX_API_CALLS_PER_TICK) {
			throw new LuaError("map API call budget exceeded");
		}
	}

	private void consumeSpawn() {
		consumeApiCall();
		if (++this.spawnsThisTick > MAX_SPAWNS_PER_TICK) {
			throw new LuaError("map spawn budget exceeded");
		}
	}

	private void checkCallbackBudget() {
		if (++this.callbacksThisTick > MAX_CALLBACKS_PER_TICK) {
			throw new LuaError("map callback budget exceeded");
		}
	}

	private void resetTickBudgets() {
		this.callbacksThisTick = 0;
		this.apiCallsThisTick = 0;
		this.spawnsThisTick = 0;
	}

	private RuntimeException scriptFailure(final String context, final Throwable error) {
		final String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
		return new IllegalStateException("map Lua failed during " + context + ": " + message, error);
	}

	private static final class ScriptTimer {
		private final int id;
		private int dueTick;
		private final int interval;
		private final LuaValue callback;

		private ScriptTimer(final int id, final int dueTick, final int interval, final LuaValue callback) {
			this.id = id;
			this.dueTick = dueTick;
			this.interval = interval;
			this.callback = callback;
		}
	}

	private static final class DeferredCallback {
		private final LuaValue function;
		private final Varargs arguments;
		private final String context;

		private DeferredCallback(final LuaValue function, final Varargs arguments, final String context) {
			this.function = function;
			this.arguments = arguments;
			this.context = context;
		}
	}

	private static final class BudgetDebugLib extends DebugLib {
		private int instructions;
		private int limit;

		private void reset(final int limit) {
			this.instructions = 0;
			this.limit = limit;
		}

		@Override
		public void onInstruction(final int pc, final Varargs v, final int top) {
			if (++this.instructions > this.limit) {
				throw new LuaError("map instruction budget exceeded");
			}
			super.onInstruction(pc, v, top);
		}
	}
}
