package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.etheller.warsmash.datasources.CompoundDataSource;
import com.etheller.warsmash.datasources.FolderDataSource;
import com.etheller.warsmash.util.AwtImageUtils;
import com.etheller.warsmash.util.ImageUtils;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent.Type;

class HeadlessWarsmashSimulationIntegrationTest {
	private static final String MAP_JSON = """
			{
			  "format": "wewar-map",
			  "formatVersion": 1,
			  "metadata": {
			    "name": "Headless combat integration",
			    "description": "Native movement, missile and damage",
			    "authorId": "integration",
			    "tags": []
			  },
			  "world": {
			    "width": 2048,
			    "height": 1024,
			    "gridSize": 32,
			    "maxEntities": 32
			  },
			  "runtime": {
			    "tileset": "L",
			    "players": [
			      { "id": "archers", "name": "Archers", "control": "human", "race": 4, "x": 320, "y": 512 },
			      { "id": "guards", "name": "Guards", "control": "computer", "race": 1, "x": 1728, "y": 512 }
			    ]
			  },
			  "terrain": {
			    "kind": "chunked-heightfield-v1",
			    "chunkSize": 32,
			    "defaultGround": "lordaeron.grass",
			    "chunks": []
			  },
			  "placements": [
			    { "entityId": "archer.1", "kind": "unit", "templateId": "earc", "x": 320, "y": 512, "ownerFaction": "archers", "facing": 0 },
			    { "entityId": "footman.1", "kind": "unit", "templateId": "hfoo", "x": 1376, "y": 512, "ownerFaction": "guards", "facing": 3.1415927 }
			  ],
			  "spawnPoints": [],
			  "modes": [{ "id": "integration", "config": {} }],
			  "logic": { "kind": "declarative-v1", "rules": [] }
			}
				""";
	private static final String PATHFINDING_MAP_JSON = """
			{
			  "format": "wewar-map",
			  "formatVersion": 1,
			  "metadata": { "name": "Pathfinding integration", "description": "Building detour", "authorId": "integration", "tags": [] },
			  "world": { "width": 2048, "height": 1536, "gridSize": 32, "maxEntities": 32 },
			  "runtime": {
			    "tileset": "L",
			    "players": [{ "id": "human", "name": "Human", "control": "human", "race": 1, "x": 320, "y": 768 }]
			  },
			  "terrain": { "kind": "chunked-heightfield-v1", "chunkSize": 32, "defaultGround": "lordaeron.grass", "chunks": [] },
			  "placements": [
			    { "entityId": "footman.1", "kind": "unit", "templateId": "hfoo", "x": 320, "y": 768, "ownerFaction": "human", "facing": 0 },
			    { "entityId": "barracks.1", "kind": "unit", "templateId": "hbar", "x": 1024, "y": 768, "ownerFaction": "human", "facing": 0 }
			  ],
			  "spawnPoints": [],
			  "modes": [{ "id": "integration", "config": {} }],
			  "logic": { "kind": "declarative-v1", "rules": [] }
			}
			""";

	private static Path gameDataPath;
	private static Path engineAssetsPath;

	@BeforeAll
	static void locateRealAssets() {
		final String gameData = System.getenv("WARSMASH_TEST_DATA_DIR");
		final String engineAssets = System.getenv("WARSMASH_ENGINE_ASSETS_DIR");
		Assumptions.assumeTrue((gameData != null) && (engineAssets != null),
				"real extracted assets were not supplied");
		gameDataPath = Path.of(gameData);
		engineAssetsPath = Path.of(engineAssets);
		ImageUtils.textureDecoder = AwtImageUtils.DECODER;
	}

	@Test
	void authoritativeAttackMovesIntoRangeLaunchesMissileAndDealsDamage() throws Exception {
		final CompoundDataSource source = new CompoundDataSource(
				Arrays.asList(new FolderDataSource(gameDataPath), new FolderDataSource(engineAssetsPath)));
		try (HeadlessWarsmashSimulation runtime = HeadlessWarsmashSimulation.create(source, MAP_JSON, 7L)) {
			final List<CUnit> units = runtime.getSimulation().getUnits();
			assertTrue(units.size() == 2, "both placements must be simulation units");
			final CUnit archer = units.stream().filter(unit -> unit.getPlayerIndex() == 0).findFirst().orElseThrow();
			final CUnit footman = units.stream().filter(unit -> unit.getPlayerIndex() == 1).findFirst().orElseThrow();
			final float startingX = archer.getX();
			final float startingLife = footman.getLife();
			runtime.drainEvents();
			runtime.issueAttackTarget(0, archer.getHandleId(), footman.getHandleId(), false);
			runtime.tick(600);

			assertNotEquals(startingX, archer.getX(), "the archer must path into attack range");
			assertTrue(footman.getLife() < startingLife, "the native projectile must apply authoritative damage");
			final List<HeadlessSimulationEvent> events = runtime.drainEvents();
			assertTrue(events.stream().anyMatch(event -> event.getType() == Type.PROJECTILE_CREATED),
					"a ranged attack must emit a projectile event");
				assertTrue(events.stream().anyMatch(event -> (event.getType() == Type.ANIMATION)
						&& event.getDetail().contains("ATTACK")), "combat must emit an attack animation event");
				assertTrue(events.stream().anyMatch(event -> (event.getType() == Type.ANIMATION)
						&& event.getDetail().contains("ATTACK") && (event.getDuration() > 0)),
						"attack animation events must preserve the authoritative damage-point and backswing duration");
				final long archerWalkTransitions = events.stream().filter(event -> (event.getType() == Type.ANIMATION)
						&& (event.getSourceHandleId() == archer.getHandleId()) && event.getDetail().contains("WALK"))
						.count();
				assertTrue(archerWalkTransitions < 20,
						"a continuous walk must be emitted as animation state changes, not restarted every tick");
				assertTrue(events.stream().anyMatch(event -> event.getType() == Type.SOUND),
						"damage must emit a positional weapon/armor sound event");
				final int firstArrowTick = events.stream().filter(event -> event.getType() == Type.PROJECTILE_CREATED)
						.mapToInt(HeadlessSimulationEvent::getGameTurnTick).min().orElseThrow();
				final int firstArrowHitTick = events.stream().filter(event -> (event.getType() == Type.SOUND)
						&& (event.getSourceHandleId() == footman.getHandleId()))
						.mapToInt(HeadlessSimulationEvent::getGameTurnTick).min().orElseThrow();
				assertTrue(firstArrowHitTick > firstArrowTick,
						"ranged damage and its impact sound must occur after the missile launch");
			assertTrue(runtime.snapshot().getStateHash() == runtime.getSimulation().computeStateHash());
			assertTrue(runtime.snapshot().getGameTimeOfDay() >= 0 && runtime.snapshot().getGameTimeOfDay() < 24,
					"the snapshot must expose the authority day/night clock");
		}
	}

	@Test
	void authoritativeMoveRoutesAroundBuildingPathingTexture() throws Exception {
		final CompoundDataSource source = new CompoundDataSource(
				Arrays.asList(new FolderDataSource(gameDataPath), new FolderDataSource(engineAssetsPath)));
		try (HeadlessWarsmashSimulation runtime = HeadlessWarsmashSimulation.create(source, PATHFINDING_MAP_JSON, 11L)) {
			final CUnit footman = runtime.getSimulation().getUnits().stream().filter(unit -> !unit.isBuilding()).findFirst()
					.orElseThrow();
			final float startingY = footman.getY();
			runtime.issueMove(0, footman.getHandleId(), 1728, 768, false);
			float greatestDetour = 0;
			for (int tick = 0; tick < 1000; tick++) {
				runtime.tick();
				greatestDetour = Math.max(greatestDetour, Math.abs(footman.getY() - startingY));
			}
			assertTrue(greatestDetour > 80, "the unit must route around the barracks footprint instead of crossing it");
			assertTrue(footman.getX() > 1600, "the detour must still reach the commanded destination");
		}
	}
}
