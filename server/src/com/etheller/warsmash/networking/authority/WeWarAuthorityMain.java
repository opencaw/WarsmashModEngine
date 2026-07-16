package com.etheller.warsmash.networking.authority;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.JsonWriter;
import com.etheller.warsmash.datasources.CompoundDataSource;
import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.datasources.FolderDataSource;
import com.etheller.warsmash.util.AwtImageUtils;
import com.etheller.warsmash.util.ImageUtils;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CItem;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationSnapshot;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessWarsmashSimulation;

/**
 * JSON-lines process boundary for the WeWar authoritative runtime. Engine logs
 * are redirected to stderr so stdout remains a machine-readable protocol.
 */
public final class WeWarAuthorityMain {
	private static final int MAX_TICKS_PER_REQUEST = 10_000;

	private final List<Path> dataDirectories;
	private final PrintStream protocolOutput;
	private HeadlessWarsmashSimulation runtime;
	private WeWarLuaRuntime luaRuntime;
	private Queue<HeadlessSimulationEvent> scriptEvents = new ArrayDeque<>();
	private boolean running = true;

	private WeWarAuthorityMain(final List<Path> dataDirectories, final PrintStream protocolOutput) {
		this.dataDirectories = dataDirectories;
		this.protocolOutput = protocolOutput;
	}

	public static void main(final String[] args) throws Exception {
		final PrintStream protocolOutput = System.out;
		System.setOut(System.err);
		ImageUtils.textureDecoder = AwtImageUtils.DECODER;
		final List<Path> directories = parseDataDirectories(args);
		if (directories.isEmpty()) {
			throw new IllegalArgumentException("at least one --data-dir is required");
		}
		final WeWarAuthorityMain process = new WeWarAuthorityMain(directories, protocolOutput);
		process.run();
	}

	private void run() throws IOException {
		try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
			String line;
			while (this.running && ((line = input.readLine()) != null)) {
				if (line.trim().isEmpty()) {
					continue;
				}
				handleLine(line);
			}
		}
		finally {
			closeRuntime();
		}
	}

	private void handleLine(final String line) {
		String requestId = "";
		try {
			final JsonValue request = new JsonReader().parse(line);
			if (!request.isObject()) {
				throw new IllegalArgumentException("request must be a JSON object");
			}
			requestId = request.getString("id", "");
			final String operation = requiredString(request, "type");
			final Map<String, Object> response = handleRequest(operation, request);
			response.put("id", requestId);
			response.put("ok", true);
			write(response);
		}
		catch (final Throwable error) {
			error.printStackTrace(System.err);
			final Map<String, Object> response = new LinkedHashMap<>();
			response.put("id", requestId);
			response.put("ok", false);
			response.put("error", error.getClass().getSimpleName());
			response.put("message", safeMessage(error));
			write(response);
		}
	}

	private Map<String, Object> handleRequest(final String operation, final JsonValue request) throws IOException {
		switch (operation) {
		case "create":
			createRuntime(request);
			return stateResponse(true);
		case "command":
			applyCommand(requireRuntime(), requiredObject(request, "command"));
			return stateResponse(false);
		case "advance":
			applyCommands(requireRuntime(), request.get("commands"));
			advanceTicks(boundedTicks(request.getInt("ticks", 1)));
			return stateResponse(true);
		case "tick":
			advanceTicks(boundedTicks(request.getInt("count", 1)));
			return stateResponse(true);
		case "snapshot":
			return stateResponse(false);
		case "spawn-unit":
			return spawnUnit(request);
		case "spawn-item":
			return spawnItem(request);
		case "spawn-destructable":
			return spawnDestructable(request);
		case "remove-unit":
			requireRuntime().removeUnit(request.getInt("handleId"));
			return stateResponse(false);
		case "close":
			closeRuntime();
			return new LinkedHashMap<>();
		case "shutdown":
			closeRuntime();
			this.running = false;
			return new LinkedHashMap<>();
		default:
			throw new IllegalArgumentException("unsupported request type: " + operation);
		}
	}

	private void createRuntime(final JsonValue request) throws IOException {
		closeRuntime();
		final JsonValue mapValue = request.get("map");
		final String mapJson;
		if (mapValue != null) {
			mapJson = mapValue.toJson(JsonWriter.OutputType.json);
		}
		else {
			mapJson = requiredString(request, "mapJson");
		}
		final long seed = request.getLong("seed", 0L);
		final JsonValue parsedMap = mapValue == null ? new JsonReader().parse(mapJson) : mapValue;
		final DataSource source = openDataSource();
		this.scriptEvents = new ArrayDeque<>();
		try {
			this.runtime = HeadlessWarsmashSimulation.create(source, mapJson, seed, this.scriptEvents::add);
			this.luaRuntime = WeWarLuaRuntime.create(parsedMap, this.runtime, seed, this.scriptEvents);
			this.luaRuntime.start();
		}
		catch (final Throwable error) {
			if (this.runtime != null) {
				this.runtime.close();
				this.runtime = null;
			}
			else {
				source.close();
			}
			this.luaRuntime = null;
			this.scriptEvents.clear();
			throw error;
		}
	}

	private void advanceTicks(final int count) {
		for (int index = 0; index < count; index++) {
			requireRuntime().tick();
			if (this.luaRuntime != null) {
				this.luaRuntime.afterSimulationTick();
			}
		}
	}

	private DataSource openDataSource() {
		final List<DataSource> sources = new ArrayList<>();
		for (final Path directory : this.dataDirectories) {
			sources.add(new FolderDataSource(directory));
		}
		return new CompoundDataSource(sources);
	}

	private void applyCommands(final HeadlessWarsmashSimulation simulation, final JsonValue commands) {
		if (commands == null) {
			return;
		}
		if (!commands.isArray()) {
			throw new IllegalArgumentException("commands must be an array");
		}
		for (final JsonValue command : commands) {
			applyCommand(simulation, command);
		}
	}

	private void applyCommand(final HeadlessWarsmashSimulation simulation, final JsonValue command) {
		if (!command.isObject()) {
			throw new IllegalArgumentException("command must be an object");
		}
		final String kind = requiredString(command, "kind");
		final int playerIndex = command.getInt("playerIndex");
		final int unitHandleId = command.getInt("unitHandleId");
		final boolean queued = command.getBoolean("queued", false);
		switch (kind) {
		case "move":
			simulation.issueMove(playerIndex, unitHandleId, command.getFloat("x"), command.getFloat("y"), queued);
			break;
		case "attack-move":
			simulation.issueAttackMove(playerIndex, unitHandleId, command.getFloat("x"), command.getFloat("y"), queued);
			break;
		case "attack-target":
			simulation.issueAttackTarget(playerIndex, unitHandleId, command.getInt("targetHandleId"), queued);
			break;
		case "stop":
			simulation.issueStop(playerIndex, unitHandleId, queued);
			break;
		case "point":
			simulation.issuePointOrder(playerIndex, unitHandleId, command.getInt("abilityHandleId"),
					command.getInt("orderId"), command.getFloat("x"), command.getFloat("y"), queued);
			break;
		case "target":
			simulation.issueTargetOrder(playerIndex, unitHandleId, command.getInt("abilityHandleId"),
					command.getInt("orderId"), command.getInt("targetHandleId"), queued);
			break;
		case "immediate":
			simulation.issueImmediateOrder(playerIndex, unitHandleId, command.getInt("abilityHandleId"),
					command.getInt("orderId"), queued);
			break;
		case "drop-item-point":
			simulation.issueDropItemAtPointOrder(playerIndex, unitHandleId, command.getInt("abilityHandleId"),
					command.getInt("orderId"), command.getInt("itemHandleId"), command.getFloat("x"),
					command.getFloat("y"), queued);
			break;
		case "drop-item-target":
			simulation.issueDropItemAtTargetOrder(playerIndex, unitHandleId, command.getInt("abilityHandleId"),
					command.getInt("orderId"), command.getInt("itemHandleId"),
					command.getInt("targetHeroHandleId"), queued);
			break;
		case "cancel-training":
			simulation.cancelTrainingItem(playerIndex, unitHandleId, command.getInt("cancelIndex"));
			break;
		case "gui-event":
			simulation.issueGuiPlayerEvent(playerIndex, command.getInt("eventId"));
			break;
		default:
			throw new IllegalArgumentException("unsupported command kind: " + kind);
		}
	}

	private Map<String, Object> spawnUnit(final JsonValue request) {
		final CUnit unit = requireRuntime().createUnit(requiredString(request, "rawcode"), request.getInt("playerIndex"),
				request.getFloat("x"), request.getFloat("y"), request.getFloat("facing", 0));
		if (unit == null) {
			throw new IllegalArgumentException("unit rawcode could not be created");
		}
		final Map<String, Object> response = stateResponse(false);
		response.put("handleId", unit.getHandleId());
		return response;
	}

	private Map<String, Object> spawnItem(final JsonValue request) {
		final CItem item = requireRuntime().createItem(requiredString(request, "rawcode"), request.getFloat("x"),
				request.getFloat("y"));
		if (item == null) {
			throw new IllegalArgumentException("item rawcode could not be created");
		}
		final Map<String, Object> response = stateResponse(false);
		response.put("handleId", item.getHandleId());
		return response;
	}

	private Map<String, Object> spawnDestructable(final JsonValue request) {
		final CDestructable destructable = requireRuntime().createDestructable(requiredString(request, "rawcode"),
				request.getFloat("x"), request.getFloat("y"), request.getFloat("facing", 0),
				request.getFloat("scale", 1), request.getInt("variation", 0));
		if (destructable == null) {
			throw new IllegalArgumentException("destructable rawcode could not be created");
		}
		final Map<String, Object> response = stateResponse(false);
		response.put("handleId", destructable.getHandleId());
		return response;
	}

	private Map<String, Object> stateResponse(final boolean includeEvents) {
		final HeadlessWarsmashSimulation simulation = requireRuntime();
		final Map<String, Object> response = new LinkedHashMap<>();
		response.put("snapshot", snapshot(simulation.snapshot(), simulation.getMap().readMapInformation().getPlayers().size()));
		if (includeEvents) {
			response.put("events", events(simulation.drainEvents()));
		}
		return response;
	}

	private static Map<String, Object> snapshot(final HeadlessSimulationSnapshot snapshot, final int playerCount) {
		final Map<String, Object> output = new LinkedHashMap<>();
		output.put("tick", snapshot.getGameTurnTick());
		output.put("gameTimeOfDay", snapshot.getGameTimeOfDay());
		output.put("stateHash", Long.toUnsignedString(snapshot.getStateHash()));
		final List<Map<String, Object>> units = new ArrayList<>();
		for (final HeadlessSimulationSnapshot.UnitState unit : snapshot.getUnits()) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("handleId", unit.getHandleId());
			value.put("typeId", unit.getTypeId());
			value.put("playerIndex", unit.getPlayerIndex());
			value.put("x", unit.getX());
			value.put("y", unit.getY());
			value.put("z", unit.getFlyHeight());
			value.put("facing", unit.getFacing());
			value.put("life", unit.getLife());
			value.put("maximumLife", unit.getMaximumLife());
			value.put("mana", unit.getMana());
			value.put("maximumMana", unit.getMaximumMana());
			value.put("speed", unit.getSpeed());
			value.put("defense", unit.getDefense());
			value.put("defenseType", unit.getDefenseType());
			value.put("collisionSize", unit.getCollisionSize());
			value.put("acquisitionRange", unit.getAcquisitionRange());
			value.put("orderId", unit.getOrderId());
			value.put("dead", unit.isDead());
			value.put("corpse", unit.isCorpse());
			value.put("boneCorpse", unit.isBoneCorpse());
			value.put("hero", unit.isHero());
			value.put("building", unit.isBuilding());
			value.put("hidden", unit.isHidden());
			value.put("constructing", unit.isConstructing());
			value.put("constructingPaused", unit.isConstructingPaused());
			value.put("constructionProgress", unit.getConstructionProgress());
			value.put("buildQueue", unit.getBuildQueue());
			value.put("buildQueueTypes", unit.getBuildQueueTypes());
			value.put("abilities", abilities(unit.getAbilities()));
			value.put("attacks", attacks(unit.getAttacks()));
			value.put("heroState", hero(unit.getHeroState()));
			units.add(value);
		}
		output.put("units", units);
		final List<Map<String, Object>> items = new ArrayList<>();
		for (final HeadlessSimulationSnapshot.ItemState item : snapshot.getItems()) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("handleId", item.getHandleId());
			value.put("typeId", item.getTypeId());
			value.put("x", item.getX());
			value.put("y", item.getY());
			value.put("life", item.getLife());
			value.put("maximumLife", item.getMaximumLife());
			value.put("charges", item.getCharges());
			value.put("dead", item.isDead());
			value.put("hidden", item.isHidden());
			value.put("carrierHandleId", item.getCarrierHandleId());
			value.put("inventorySlot", item.getInventorySlot());
			items.add(value);
		}
		output.put("items", items);
		final List<Map<String, Object>> destructables = new ArrayList<>();
		for (final HeadlessSimulationSnapshot.DestructableState destructable : snapshot.getDestructables()) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("handleId", destructable.getHandleId());
			value.put("x", destructable.getX());
			value.put("y", destructable.getY());
			value.put("life", destructable.getLife());
			value.put("maximumLife", destructable.getMaximumLife());
			value.put("dead", destructable.isDead());
			destructables.add(value);
		}
		output.put("destructables", destructables);
		final List<Map<String, Object>> players = new ArrayList<>();
		for (int index = 0; (index < playerCount) && (index < snapshot.getPlayers().size()); index++) {
			final HeadlessSimulationSnapshot.PlayerState player = snapshot.getPlayers().get(index);
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("playerIndex", player.getPlayerIndex());
			value.put("name", player.getName());
			value.put("team", player.getTeam());
			value.put("color", player.getColor());
			value.put("controller", player.getController());
			value.put("gold", player.getGold());
			value.put("lumber", player.getLumber());
			value.put("foodUsed", player.getFoodUsed());
			value.put("foodCap", player.getFoodCap());
			value.put("foodCapCeiling", player.getFoodCapCeiling());
			players.add(value);
		}
		output.put("players", players);
		return output;
	}

	private static List<Map<String, Object>> abilities(
			final List<HeadlessSimulationSnapshot.AbilityState> abilities) {
		final List<Map<String, Object>> output = new ArrayList<>();
		for (final HeadlessSimulationSnapshot.AbilityState ability : abilities) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("handleId", ability.getHandleId());
			value.put("code", ability.getCode());
			value.put("alias", ability.getAlias());
			value.put("category", ability.getCategory());
			value.put("level", ability.getLevel());
			value.put("disabled", ability.isDisabled());
			value.put("iconShowing", ability.isIconShowing());
			value.put("physical", ability.isPhysical());
			value.put("universal", ability.isUniversal());
			value.put("cooldownRemaining", ability.getCooldownRemaining());
			value.put("cooldownTotal", ability.getCooldownTotal());
			value.put("manaCost", ability.getManaCost());
			value.put("goldCost", ability.getGoldCost());
			value.put("lumberCost", ability.getLumberCost());
			value.put("foodCost", ability.getFoodCost());
			value.put("usesRemaining", ability.getUsesRemaining());
			value.put("autocastActive", ability.isAutocastActive());
			value.put("itemAbility", ability.isItemAbility());
			final List<Map<String, Object>> commands = new ArrayList<>();
			for (final HeadlessSimulationSnapshot.CommandState command : ability.getCommands()) {
				final Map<String, Object> commandValue = new LinkedHashMap<>();
				commandValue.put("orderId", command.getOrderId());
				commandValue.put("action", command.getAction());
				commandValue.put("target", command.getTarget());
				commandValue.put("dataId", command.getDataId());
				commands.add(commandValue);
			}
			value.put("commands", commands);
			output.add(value);
		}
		return output;
	}

	private static List<Map<String, Object>> attacks(final List<HeadlessSimulationSnapshot.AttackState> attacks) {
		final List<Map<String, Object>> output = new ArrayList<>();
		for (final HeadlessSimulationSnapshot.AttackState attack : attacks) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("minimumDamage", attack.getMinimumDamage());
			value.put("maximumDamage", attack.getMaximumDamage());
			value.put("range", attack.getRange());
			value.put("cooldown", attack.getCooldown());
			value.put("animationDamagePoint", attack.getAnimationDamagePoint());
			value.put("animationBackswingPoint", attack.getAnimationBackswingPoint());
			value.put("attackType", attack.getAttackType());
			value.put("weaponType", attack.getWeaponType());
			value.put("weaponSound", attack.getWeaponSound());
			value.put("targetsAllowed", attack.getTargetsAllowed());
			value.put("projectileArt", attack.getProjectileArt());
			value.put("projectileSpeed", attack.getProjectileSpeed());
			value.put("projectileArc", attack.getProjectileArc());
			value.put("projectileHoming", attack.isProjectileHoming());
			output.add(value);
		}
		return output;
	}

	private static Map<String, Object> hero(final HeadlessSimulationSnapshot.HeroState hero) {
		if (hero == null) {
			return null;
		}
		final Map<String, Object> value = new LinkedHashMap<>();
		value.put("level", hero.getLevel());
		value.put("experience", hero.getExperience());
		value.put("skillPoints", hero.getSkillPoints());
		value.put("strength", hero.getStrength());
		value.put("agility", hero.getAgility());
		value.put("intelligence", hero.getIntelligence());
		value.put("properName", hero.getProperName());
		value.put("awaitingRevive", hero.isAwaitingRevive());
		value.put("reviving", hero.isReviving());
		return value;
	}

	private static List<Map<String, Object>> events(final List<HeadlessSimulationEvent> events) {
		final List<Map<String, Object>> output = new ArrayList<>();
		for (final HeadlessSimulationEvent event : events) {
			final Map<String, Object> value = new LinkedHashMap<>();
			value.put("sequenceId", Long.toUnsignedString(event.getSequenceId()));
			value.put("tick", event.getGameTurnTick());
			value.put("type", event.getType().name());
			value.put("sourceHandleId", event.getSourceHandleId());
			value.put("targetHandleId", event.getTargetHandleId());
			value.put("alias", event.getAlias() == null ? null : event.getAlias().asStringValue());
			value.put("x", event.getX());
			value.put("y", event.getY());
			value.put("z", event.getZ());
			value.put("speed", event.getSpeed());
			value.put("duration", event.getDuration());
			value.put("detail", event.getDetail());
			output.add(value);
		}
		return output;
	}

	private HeadlessWarsmashSimulation requireRuntime() {
		if (this.runtime == null) {
			throw new IllegalStateException("runtime has not been created");
		}
		return this.runtime;
	}

	private void closeRuntime() throws IOException {
		if (this.runtime != null) {
			this.runtime.close();
			this.runtime = null;
		}
		this.luaRuntime = null;
		this.scriptEvents.clear();
	}

	private void write(final Map<String, Object> response) {
		this.protocolOutput.println(toJsonValue(response).toJson(JsonWriter.OutputType.json));
		this.protocolOutput.flush();
	}

	private static JsonValue toJsonValue(final Object value) {
		if (value == null) {
			return new JsonValue(JsonValue.ValueType.nullValue);
		}
		if (value instanceof Map<?, ?>) {
			final JsonValue object = new JsonValue(JsonValue.ValueType.object);
			for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
				object.addChild(String.valueOf(entry.getKey()), toJsonValue(entry.getValue()));
			}
			return object;
		}
		if (value instanceof Iterable<?>) {
			final JsonValue array = new JsonValue(JsonValue.ValueType.array);
			for (final Object item : (Iterable<?>) value) {
				array.addChild(toJsonValue(item));
			}
			return array;
		}
		if (value instanceof Boolean) {
			return new JsonValue((Boolean) value);
		}
		if ((value instanceof Float) || (value instanceof Double)) {
			return new JsonValue(((Number) value).doubleValue());
		}
		if (value instanceof Number) {
			return new JsonValue(((Number) value).longValue());
		}
		return new JsonValue(String.valueOf(value));
	}

	private static JsonValue requiredObject(final JsonValue value, final String field) {
		final JsonValue child = value.get(field);
		if ((child == null) || !child.isObject()) {
			throw new IllegalArgumentException(field + " must be an object");
		}
		return child;
	}

	private static String requiredString(final JsonValue value, final String field) {
		final String result = value.getString(field, null);
		if ((result == null) || result.trim().isEmpty()) {
			throw new IllegalArgumentException(field + " is required");
		}
		return result;
	}

	private static int boundedTicks(final int ticks) {
		if ((ticks < 0) || (ticks > MAX_TICKS_PER_REQUEST)) {
			throw new IllegalArgumentException("tick count is outside the allowed range");
		}
		return ticks;
	}

	private static String safeMessage(final Throwable error) {
		final String message = error.getMessage();
		return (message == null) || message.isEmpty() ? error.getClass().getSimpleName() : message;
	}

	private static List<Path> parseDataDirectories(final String[] args) {
		final List<Path> directories = new ArrayList<>();
		for (int index = 0; index < args.length; index++) {
			final String argument = args[index];
			if (argument.startsWith("--data-dir=")) {
				directories.add(Path.of(argument.substring("--data-dir=".length())));
			}
			else if ("--data-dir".equals(argument)) {
				if (++index >= args.length) {
					throw new IllegalArgumentException("--data-dir requires a value");
				}
				directories.add(Path.of(args[index]));
			}
			else {
				throw new IllegalArgumentException("unsupported argument: " + argument);
			}
		}
		if (directories.isEmpty()) {
			final String environment = System.getenv("WARSMASH_DATA_DIRS");
			if ((environment != null) && !environment.trim().isEmpty()) {
				Arrays.stream(environment.split(java.util.regex.Pattern.quote(File.pathSeparator)))
						.filter(value -> !value.isBlank()).map(Path::of).forEach(directories::add);
			}
		}
		for (final Path directory : directories) {
			if (!directory.toFile().isDirectory()) {
				throw new IllegalArgumentException("data directory does not exist: " + directory);
			}
		}
		return directories;
	}
}
