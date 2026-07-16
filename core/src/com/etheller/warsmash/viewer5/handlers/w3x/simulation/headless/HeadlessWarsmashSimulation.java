package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Random;

import com.badlogic.gdx.math.Rectangle;
import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.parsers.w3x.doo.Doodad;
import com.etheller.warsmash.parsers.w3x.objectdata.Warcraft3MapRuntimeObjectData;
import com.etheller.warsmash.parsers.w3x.unitsdoo.Unit;
import com.etheller.warsmash.parsers.w3x.w3e.Corner;
import com.etheller.warsmash.parsers.w3x.w3e.War3MapW3e;
import com.etheller.warsmash.parsers.w3x.w3i.Player;
import com.etheller.warsmash.parsers.w3x.w3i.War3MapW3i;
import com.etheller.warsmash.parsers.wewar.WeWarMapData;
import com.etheller.warsmash.units.DataTable;
import com.etheller.warsmash.units.Element;
import com.etheller.warsmash.units.GameObject;
import com.etheller.warsmash.units.ObjectData;
import com.etheller.warsmash.util.ImageUtils;
import com.etheller.warsmash.util.RgbaImage;
import com.etheller.warsmash.util.StringBundle;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.util.WarsmashConstants;
import com.etheller.warsmash.util.WorldEditStrings;
import com.etheller.warsmash.viewer5.handlers.w3x.environment.PathingGrid;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CItem;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CWidget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbilityAttack;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbilityMove;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.ai.AIDifficulty;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.config.CBasePlayer;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.config.War3MapConfig;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.CAttackType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAbilityProjectileListener;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationRenderController.PathingImageResolver;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationRenderController.TerrainSampler;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.orders.OrderIds;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CMapControl;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CPlayerUnitOrderExecutor;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CRace;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.trigger.enumtypes.CPlayerSlotState;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.trigger.enumtypes.CDamageType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.trigger.enumtypes.CEffectType;
import com.etheller.warsmash.viewer5.handlers.w3x.ui.command.CommandErrorListener;

/**
 * Server-side authoritative Warsmash game created directly from a
 * {@code wewar-map} JSON document. It owns simulation ticks, commands, native
 * combat/pathfinding and client-facing state/event output.
 */
public final class HeadlessWarsmashSimulation implements AutoCloseable {
	private final WeWarMapData map;
	private final CSimulation simulation;
	private final HeadlessSimulationRenderController renderController;
	private final Queue<HeadlessSimulationEvent> pendingEvents;

	public static HeadlessWarsmashSimulation create(final DataSource gameDataSource, final String mapJson,
			final long randomSeed) throws IOException {
		return create(gameDataSource, mapJson, randomSeed, HeadlessSimulationEventListener.DO_NOTHING);
	}

	public static HeadlessWarsmashSimulation create(final DataSource gameDataSource, final String mapJson,
			final long randomSeed, final HeadlessSimulationEventListener downstreamListener) throws IOException {
		if (gameDataSource == null) {
			throw new IllegalArgumentException("gameDataSource is required");
		}
		initializeConstants(gameDataSource);
		final WeWarMapData map = WeWarMapData.fromJson(gameDataSource, mapJson);
		final Queue<HeadlessSimulationEvent> events = new ArrayDeque<>();
		final HeadlessSimulationEventListener eventListener = event -> {
			events.add(event);
			if (downstreamListener != null) {
				downstreamListener.onEvent(event);
			}
		};

		final War3MapW3i information = map.readMapInformation();
		final War3MapW3e environment = map.readEnvironment();
		final Warcraft3MapRuntimeObjectData objectData = map.readModifications();
		final DataTable miscData = loadMiscData(map);
		final PathingGrid pathingGrid = new PathingGrid(map.readPathing(), environment.getCenterOffset());
		final TerrainSampler terrainSampler = new MapTerrainSampler(environment);
		final PathingImageCache pathingImages = new PathingImageCache(map);
		final PathingImageResolver unitPathing = pathingImages.resolver(objectData.getUnits(), "pathTex");
		final PathingImageResolver destructablePathing = pathingImages.resolver(objectData.getDestructibles(),
				"pathTex");
		final PathingImageResolver destructableDeathPathing = pathingImages.resolver(objectData.getDestructibles(),
				"pathTexDeath");
		final HeadlessSimulationRenderController renderController = new HeadlessSimulationRenderController(
				eventListener, terrainSampler, unitPathing, destructablePathing, destructableDeathPathing);
		final War3MapConfig mapConfig = createMapConfig(information);
		final Rectangle mapBounds = new Rectangle(environment.getCenterOffset()[0], environment.getCenterOffset()[1],
				(environment.getMapSize()[0] - 1) * 128f, (environment.getMapSize()[1] - 1) * 128f);
		final CommandErrorListener commandErrors = new CommandErrorListener() {
			@Override
			public void showInterfaceError(final int playerIndex, final String message) {
				renderController.emitCommandError(playerIndex, message);
			}

			@Override
			public void showCommandErrorWithoutSound(final int playerIndex, final String message) {
				renderController.emitCommandError(playerIndex, message);
			}

			@Override
			public void showUpgradeCompleteAlert(final int playerIndex, final War3ID queuedRawcode, final int level) {
				renderController.emitUpgradeComplete(playerIndex, queuedRawcode, level);
			}
		};
		final CSimulation simulation = new CSimulation(mapConfig, information.getVersion(), miscData,
				objectData.getUnits(), objectData.getItems(), objectData.getDestructibles(), objectData.getAbilities(),
				objectData.getUpgrades(), objectData.getStandardUpgradeEffectMeta(), renderController, pathingGrid,
				mapBounds, new Random(randomSeed), commandErrors);
		renderController.attachSimulation(simulation);
		simulation.setGameTimeOfDayImmediate(12f);
		spawnPlacements(map, information, objectData, simulation);
		return new HeadlessWarsmashSimulation(map, simulation, renderController, events);
	}

	private HeadlessWarsmashSimulation(final WeWarMapData map, final CSimulation simulation,
			final HeadlessSimulationRenderController renderController,
			final Queue<HeadlessSimulationEvent> pendingEvents) {
		this.map = map;
		this.simulation = simulation;
		this.renderController = renderController;
		this.pendingEvents = pendingEvents;
	}

	public CSimulation getSimulation() {
		return this.simulation;
	}

	public WeWarMapData getMap() {
		return this.map;
	}

	public void tick() {
		this.simulation.update();
		this.renderController.updateTextTags(WarsmashConstants.SIMULATION_STEP_TIME);
	}

	public void tick(final int count) {
		if (count < 0) {
			throw new IllegalArgumentException("count must not be negative");
		}
		for (int index = 0; index < count; index++) {
			tick();
		}
	}

	public HeadlessSimulationSnapshot snapshot() {
		return HeadlessSimulationSnapshot.capture(this.simulation);
	}

	public List<HeadlessSimulationEvent> drainEvents() {
		if (this.pendingEvents.isEmpty()) {
			return Collections.emptyList();
		}
		final List<HeadlessSimulationEvent> events = new ArrayList<>(this.pendingEvents.size());
		HeadlessSimulationEvent event;
		while ((event = this.pendingEvents.poll()) != null) {
			events.add(event);
		}
		return events;
	}

	public int findAbilityHandle(final int unitHandleId, final War3ID abilityCode) {
		final CUnit unit = requireUnit(unitHandleId);
		for (final CAbility ability : unit.getAbilities()) {
			if (abilityCode.equals(ability.getCode())) {
				return ability.getHandleId();
			}
		}
		throw new IllegalArgumentException("unit does not have ability " + abilityCode.asStringValue());
	}

	public void issuePointOrder(final int playerIndex, final int unitHandleId, final int abilityHandleId,
			final int orderId, final float x, final float y, final boolean queued) {
		orderExecutor(playerIndex).issuePointOrder(unitHandleId, abilityHandleId, orderId, x, y, queued);
	}

	public void issueTargetOrder(final int playerIndex, final int unitHandleId, final int abilityHandleId,
			final int orderId, final int targetHandleId, final boolean queued) {
		orderExecutor(playerIndex).issueTargetOrder(unitHandleId, abilityHandleId, orderId, targetHandleId, queued);
	}

	public void issueImmediateOrder(final int playerIndex, final int unitHandleId, final int abilityHandleId,
			final int orderId, final boolean queued) {
		orderExecutor(playerIndex).issueImmediateOrder(unitHandleId, abilityHandleId, orderId, queued);
	}

	public void issueDropItemAtPointOrder(final int playerIndex, final int unitHandleId,
			final int abilityHandleId, final int orderId, final int itemHandleId, final float x, final float y,
			final boolean queued) {
		orderExecutor(playerIndex).issueDropItemAtPointOrder(unitHandleId, abilityHandleId, orderId, itemHandleId,
				x, y, queued);
	}

	public void issueDropItemAtTargetOrder(final int playerIndex, final int unitHandleId,
			final int abilityHandleId, final int orderId, final int itemHandleId, final int targetHeroHandleId,
			final boolean queued) {
		orderExecutor(playerIndex).issueDropItemAtTargetOrder(unitHandleId, abilityHandleId, orderId, itemHandleId,
				targetHeroHandleId, queued);
	}

	public void cancelTrainingItem(final int playerIndex, final int unitHandleId, final int cancelIndex) {
		orderExecutor(playerIndex).unitCancelTrainingItem(unitHandleId, cancelIndex);
	}

	public void issueGuiPlayerEvent(final int playerIndex, final int eventId) {
		orderExecutor(playerIndex).issueGuiPlayerEvent(eventId);
	}

	public void issueMove(final int playerIndex, final int unitHandleId, final float x, final float y,
			final boolean queued) {
		issuePointOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, CAbilityMove.CODE), OrderIds.move, x,
				y, queued);
	}

	public void issueAttackMove(final int playerIndex, final int unitHandleId, final float x, final float y,
			final boolean queued) {
		issuePointOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, War3ID.fromString("Aatk")),
				OrderIds.attack, x, y, queued);
	}

	public void issueAttackTarget(final int playerIndex, final int unitHandleId, final int targetHandleId,
			final boolean queued) {
		issueTargetOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, War3ID.fromString("Aatk")),
				OrderIds.attack, targetHandleId, queued);
	}

	public void issueStop(final int playerIndex, final int unitHandleId, final boolean queued) {
		issueImmediateOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, CAbilityMove.CODE), OrderIds.stop,
				queued);
	}

	public void issueHarvest(final int playerIndex, final int unitHandleId, final int targetHandleId,
			final boolean queued) {
		issueTargetOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, War3ID.fromString("Ahar")),
				OrderIds.harvest, targetHandleId, queued);
	}

	public void issueBuild(final int playerIndex, final int unitHandleId, final String rawcode, final float x,
			final float y, final boolean queued) {
		issuePointOrder(playerIndex, unitHandleId, findAbilityHandle(unitHandleId, War3ID.fromString("AHbu")),
				War3ID.fromString(rawcode).getValue(), x, y, queued);
	}

	public void issueTrain(final int playerIndex, final int buildingHandleId, final String rawcode,
			final boolean queued) {
		issueImmediateOrder(playerIndex, buildingHandleId,
				findAbilityHandle(buildingHandleId, War3ID.fromString("Aque")),
				War3ID.fromString(rawcode).getValue(), queued);
	}

	public void issueLearnSkill(final int playerIndex, final int heroHandleId, final String rawcode,
			final boolean queued) {
		issueImmediateOrder(playerIndex, heroHandleId, findAbilityHandle(heroHandleId, War3ID.fromString("AHer")),
				War3ID.fromString(rawcode).getValue(), queued);
	}

	public CUnit createUnit(final String rawcode, final int playerIndex, final float x, final float y,
			final float facingDegrees) {
		final CUnit unit = this.simulation.createUnitSimple(War3ID.fromString(rawcode), playerIndex, x, y, facingDegrees);
		this.simulation.flushPendingUnitChanges();
		this.simulation.refreshFogOfWar();
		return unit;
	}

	public CItem createItem(final String rawcode, final float x, final float y) {
		return this.simulation.createItem(War3ID.fromString(rawcode), x, y);
	}

	public CDestructable createDestructable(final String rawcode, final float x, final float y,
			final float facingDegrees, final float scale, final int variation) {
		return this.simulation.createDestructable(War3ID.fromString(rawcode), x, y, facingDegrees, scale, variation);
	}

	public void removeUnit(final int handleId) {
		this.simulation.removeUnit(requireUnit(handleId));
		this.simulation.flushPendingUnitChanges();
	}

	public void setUnitType(final int handleId, final String rawcode, final boolean updateArt) {
		requireUnit(handleId).setTypeId(this.simulation, War3ID.fromString(rawcode), updateArt);
	}

	public float applySpellDamage(final int sourceHandleId, final int targetHandleId, final float amount) {
		if (!Float.isFinite(amount) || (amount < 0)) {
			throw new IllegalArgumentException("damage amount must be finite and non-negative");
		}
		final CUnit source = requireUnit(sourceHandleId);
		final CWidget target = requireWidget(targetHandleId);
		return target.damage(this.simulation, source, false, true, CAttackType.SPELLS, CDamageType.MAGIC, null,
				amount);
	}

	public void healUnit(final int handleId, final float amount) {
		if (!Float.isFinite(amount) || (amount < 0)) {
			throw new IllegalArgumentException("heal amount must be finite and non-negative");
		}
		requireUnit(handleId).heal(this.simulation, amount);
	}

	public void createEffectOnUnit(final int handleId, final String effectPath) {
		this.simulation.createEffectOnUnit(requireUnit(handleId), effectPath);
	}

	public void createEffectAtPoint(final String rawcode, final String effectType, final float x, final float y,
			final float facing, final int index) {
		this.simulation.spawnTemporarySpellEffectOnPoint(x, y, facing, War3ID.fromString(rawcode),
				CEffectType.valueOf(effectType.toUpperCase(Locale.US)), index);
	}

	public void playAbilitySound(final int handleId, final String rawcode) {
		this.simulation.unitSoundEffectEvent(requireUnit(handleId), War3ID.fromString(rawcode));
	}

	public void launchAbilityProjectile(final int sourceHandleId, final int targetHandleId, final String rawcode,
			final float speed, final boolean homing, final Runnable onHit) {
		if (!Float.isFinite(speed) || (speed <= 0)) {
			throw new IllegalArgumentException("projectile speed must be finite and positive");
		}
		final CUnit source = requireUnit(sourceHandleId);
		final CWidget target = requireWidget(targetHandleId);
		this.simulation.createProjectile(source, War3ID.fromString(rawcode), source.getX(), source.getY(),
				(float) source.angleTo(target), speed, homing, target, new CAbilityProjectileListener() {
					@Override
					public void onLaunch(final CSimulation game, final CProjectile projectile,
							final com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityTarget target) {
					}

					@Override
					public void onHit(final CSimulation game, final CProjectile projectile,
							final com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityTarget target) {
						if (onHit != null) {
							onHit.run();
						}
					}
				});
	}

	@Override
	public void close() throws IOException {
		this.map.close();
	}

	private CUnit requireUnit(final int handleId) {
		final CUnit unit = this.simulation.getUnit(handleId);
		if (unit == null) {
			throw new IllegalArgumentException("unknown unit handle " + handleId);
		}
		return unit;
	}

	private CWidget requireWidget(final int handleId) {
		final CWidget widget = this.simulation.getWidget(handleId);
		if (widget == null) {
			throw new IllegalArgumentException("unknown widget handle " + handleId);
		}
		return widget;
	}

	private CPlayerUnitOrderExecutor orderExecutor(final int playerIndex) {
		if ((playerIndex < 0) || (playerIndex >= WarsmashConstants.MAX_PLAYERS)) {
			throw new IllegalArgumentException("invalid player index " + playerIndex);
		}
		return this.simulation.getDefaultPlayerUnitOrderExecutor(playerIndex);
	}

	private static void initializeConstants(final DataSource dataSource) throws IOException {
		if (WarsmashConstants.RACE_MANAGER != null) {
			return;
		}
		try (InputStream input = dataSource.getResourceAsStream("warsmash.ini")) {
			if (input == null) {
				throw new IOException("warsmash.ini is required to initialize the authoritative simulation");
			}
			final DataTable configuration = new DataTable(StringBundle.EMPTY);
			configuration.readTXT(input, true);
			final Element emulator = configuration.get("Emulator");
			if (emulator == null) {
				throw new IOException("warsmash.ini is missing [Emulator]");
			}
			WarsmashConstants.loadConstants(emulator, configuration);
		}
	}

	private static DataTable loadMiscData(final DataSource dataSource) throws IOException {
		final DataTable miscData = new DataTable(new WorldEditStrings(dataSource));
		readRequiredText(miscData, dataSource, "UI\\MiscData.txt");
		readRequiredText(miscData, dataSource, "Units\\MiscData.txt");
		readRequiredText(miscData, dataSource, "Units\\MiscGame.txt");
		readRequiredText(miscData, dataSource, "UI\\MiscUI.txt");
		readRequiredText(miscData, dataSource, "UI\\SoundInfo\\MiscData.txt");
		if (dataSource.has("war3mapMisc.txt")) {
			readRequiredText(miscData, dataSource, "war3mapMisc.txt");
		}
		final Element misc = miscData.get("Misc");
		if (misc == null) {
			throw new IOException("misc data is missing [Misc]");
		}
		if (!misc.hasField("UpkeepUsage")) {
			misc.setField("UpkeepUsage", "50,80,10000,10000,10000,10000,10000,10000,10000,10000");
		}
		if (!misc.hasField("UpkeepGoldTax")) {
			misc.setField("UpkeepGoldTax", "0.00,0.30,0.60,0.60,0.60,0.60,0.60,0.60,0.60,0.60");
		}
		if (!misc.hasField("UpkeepLumberTax")) {
			misc.setField("UpkeepLumberTax", "0.00,0.00,0.00,0.00,0.00,0.00,0.00,0.00,0.00,0.00");
		}
		return miscData;
	}

	private static void readRequiredText(final DataTable table, final DataSource dataSource, final String path)
			throws IOException {
		try (InputStream input = dataSource.getResourceAsStream(path)) {
			if (input == null) {
				throw new IOException("missing required game data: " + path);
			}
			table.readTXT(input, true);
		}
	}

	private static War3MapConfig createMapConfig(final War3MapW3i information) {
		final War3MapConfig config = new War3MapConfig(WarsmashConstants.MAX_PLAYERS);
		config.setMapName(information.getName());
		config.setMapDescription(information.getDescription());
		config.setPlayerCount(information.getPlayers().size());
		config.setTeamCount(information.getPlayers().size());
		for (int index = 0; index < information.getPlayers().size(); index++) {
			final Player mapPlayer = information.getPlayers().get(index);
			final CBasePlayer player = config.getPlayer(index);
			config.defineStartLocation(index, mapPlayer.getStartLocation()[0], mapPlayer.getStartLocation()[1]);
			player.setStartLocationIndex(index);
			player.setName(mapPlayer.getName());
			player.setTeam(index);
			player.setController(mapPlayer.getType() == 2 ? CMapControl.COMPUTER : CMapControl.USER);
			player.setSlotState(CPlayerSlotState.PLAYING);
			if (mapPlayer.getType() == 2) {
				player.setAIDifficulty(AIDifficulty.NORMAL);
			}
			final CRace race = WarsmashConstants.RACE_MANAGER.getRace(mapPlayer.getRace());
			player.setRacePref(race == null ? WarsmashConstants.RACE_MANAGER.getRandomRacePreference()
					: WarsmashConstants.RACE_MANAGER.getRacePreferenceForRace(race));
		}
		return config;
	}

	private static void spawnPlacements(final WeWarMapData map, final War3MapW3i information,
			final Warcraft3MapRuntimeObjectData objectData, final CSimulation simulation) throws IOException {
		for (final Unit placement : map.readUnits(information).getUnits()) {
			final War3ID typeId = placement.getId();
			if (objectData.getUnits().get(typeId) != null) {
				final int playerIndex = placement.getPlayer();
				if ((playerIndex < 0) || (playerIndex >= WarsmashConstants.MAX_PLAYERS)) {
					throw new IOException("unit placement has invalid player index: " + playerIndex);
				}
				final CUnit unit = simulation.createUnit(typeId, playerIndex, placement.getLocation()[0],
						placement.getLocation()[1], (float) Math.toDegrees(placement.getAngle()));
				if (unit == null) {
					throw new IOException("failed to create unit " + typeId.asStringValue());
				}
				if (placement.getHitpoints() >= 0) {
					unit.setLife(simulation, unit.getMaximumLife() * (placement.getHitpoints() / 100f));
				}
				if (placement.getMana() >= 0) {
					unit.setMana(Math.min(placement.getMana(), unit.getMaximumMana()));
				}
				if (placement.getGoldAmount() != 0) {
					unit.setGold(placement.getGoldAmount());
				}
				if (placement.getTargetAcquisition() >= 0) {
					unit.setAcquisitionRange(placement.getTargetAcquisition());
				}
				if ((unit.getHeroData() != null) && (placement.getHeroLevel() > 1)) {
					unit.getHeroData().setHeroLevel(simulation, unit, placement.getHeroLevel(), false);
				}
			}
			else if (objectData.getItems().get(typeId) != null) {
				final CItem item = simulation.createItem(typeId, placement.getLocation()[0], placement.getLocation()[1]);
				if (item == null) {
					throw new IOException("failed to create item " + typeId.asStringValue());
				}
			}
			else {
				throw new IOException("unknown unit or item rawcode: " + typeId.asStringValue());
			}
		}
		simulation.unitsLoaded();
		for (final Doodad placement : map.readDoodads(information).getDoodads()) {
			if (objectData.getDestructibles().get(placement.getId()) == null) {
				continue;
			}
			final CDestructable destructable = simulation.createDestructableZ(placement.getId(),
					placement.getLocation()[0], placement.getLocation()[1], placement.getLocation()[2],
					(float) Math.toDegrees(placement.getAngle()), placement.getScale()[0], placement.getVariation());
			if (destructable == null) {
				throw new IOException("failed to create destructable " + placement.getId().asStringValue());
			}
			destructable.setLife(simulation, destructable.getMaxLife() * (placement.getLife() / 100f));
		}
		simulation.refreshFogOfWar();
	}

	private static final class PathingImageCache {
		private final DataSource dataSource;
		private final Map<String, RgbaImage> images = new HashMap<>();

		private PathingImageCache(final DataSource dataSource) {
			this.dataSource = dataSource;
		}

		private PathingImageResolver resolver(final ObjectData objectData, final String field) {
			return rawcode -> {
				final GameObject row = objectData.get(rawcode);
				if (row == null) {
					return null;
				}
				final String path = row.getFieldAsString(field, 0);
				if ((path == null) || path.isEmpty() || "_".equals(path)) {
					return null;
				}
				return load(path);
			};
		}

		private RgbaImage load(final String path) {
			final String key = path.toLowerCase(Locale.ROOT);
			if (this.images.containsKey(key)) {
				return this.images.get(key);
			}
			if (ImageUtils.textureDecoder == null) {
				throw new IllegalStateException("ImageUtils.textureDecoder must be configured for pathing textures");
			}
			final ImageUtils.DecodedImage decoded = ImageUtils.getAnyExtensionImageData(this.dataSource, path);
			final RgbaImage image = decoded == null ? null : decoded.getImageData();
			if (image == null) {
				throw new IllegalStateException("missing pathing texture " + path);
			}
			this.images.put(key, image);
			return image;
		}
	}

	private static final class MapTerrainSampler implements TerrainSampler {
		private final Corner[][] corners;
		private final float[] centerOffset;
		private final int width;
		private final int height;

		private MapTerrainSampler(final War3MapW3e environment) {
			this.corners = environment.getCorners();
			this.centerOffset = environment.getCenterOffset();
			this.width = environment.getMapSize()[0];
			this.height = environment.getMapSize()[1];
		}

		@Override
		public float getGroundHeight(final float x, final float y) {
			final float mapX = (x - this.centerOffset[0]) / 128f;
			final float mapY = (y - this.centerOffset[1]) / 128f;
			final int cellX = (int) mapX;
			final int cellY = (int) mapY;
			if ((cellX < 0) || (cellY < 0) || (cellX >= (this.width - 1)) || (cellY >= (this.height - 1))) {
				return 0;
			}
			final float bottomLeft = this.corners[cellY][cellX].computeFinalGroundHeight();
			final float bottomRight = this.corners[cellY][cellX + 1].computeFinalGroundHeight();
			final float topLeft = this.corners[cellY + 1][cellX].computeFinalGroundHeight();
			final float topRight = this.corners[cellY + 1][cellX + 1].computeFinalGroundHeight();
			final float squareX = mapX - cellX;
			final float squareY = mapY - cellY;
			final float heightValue;
			if ((squareX + squareY) < 1) {
				heightValue = bottomLeft + ((bottomRight - bottomLeft) * squareX)
						+ ((topLeft - bottomLeft) * squareY);
			}
			else {
				heightValue = topRight + ((bottomRight - topRight) * (1 - squareY))
						+ ((topLeft - topRight) * (1 - squareX));
			}
			return heightValue * 128f;
		}

		@Override
		public int getLayerHeight(final float x, final float y) {
			final Corner corner = corner(x, y);
			return corner == null ? 999 : corner.getLayerHeight();
		}

		@Override
		public boolean isRomp(final float x, final float y) {
			final Corner corner = corner(x, y);
			return (corner != null) && corner.isRamp();
		}

		@Override
		public boolean isWater(final float x, final float y) {
			final Corner corner = corner(x, y);
			return (corner != null) && (corner.getWater() != 0);
		}

		private Corner corner(final float x, final float y) {
			final int cornerX = Math.round((x - this.centerOffset[0]) / 128f);
			final int cornerY = Math.round((y - this.centerOffset[1]) / 128f);
			if ((cornerX < 0) || (cornerY < 0) || (cornerX >= this.width) || (cornerY >= this.height)) {
				return null;
			}
			return this.corners[cornerY][cornerX];
		}
	}
}
