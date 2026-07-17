package com.etheller.warsmash.networking.authority;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.badlogic.gdx.utils.JsonReader;
import com.etheller.warsmash.datasources.CompoundDataSource;
import com.etheller.warsmash.datasources.FolderDataSource;
import com.etheller.warsmash.util.AwtImageUtils;
import com.etheller.warsmash.util.ImageUtils;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessWarsmashSimulation;

class WeWarLuaRuntimeIntegrationTest {
	private static final String SCRIPTED_MAP = """
			{
			  "format": "wewar-map",
			  "formatVersion": 1,
			  "metadata": { "name": "Lua integration", "description": "", "authorId": "test", "tags": [] },
			  "world": { "width": 1024, "height": 1024, "gridSize": 32, "maxEntities": 16 },
			  "runtime": {
			    "tileset": "L",
			    "players": [
			      { "id": "p0", "name": "P0", "control": "human", "race": 1, "x": 256, "y": 512 },
			      { "id": "p1", "name": "P1", "control": "computer", "race": 1, "x": 768, "y": 512 }
			    ]
			  },
			  "terrain": { "kind": "chunked-heightfield-v1", "chunkSize": 32, "defaultGround": "lordaeron.grass", "chunks": [] },
			  "placements": [
			    { "entityId": "a", "kind": "unit", "templateId": "hfoo", "x": 256, "y": 512, "ownerFaction": "p0" },
			    { "entityId": "b", "kind": "unit", "templateId": "hfoo", "x": 768, "y": 512, "ownerFaction": "p1" }
			  ],
			  "spawnPoints": [],
			  "modes": [{ "id": "test", "config": {} }],
			  "logic": {
			    "kind": "lua-v1",
			    "source": "local attacker, target\\nwewar.on('game_start', function()\\n local units=wewar.units()\\n attacker=units[1].handle\\n target=units[2].handle\\n wewar.set_resources(0,123,45)\\n wewar.after(2,function() wewar.damage(attacker,target,50) end)\\nend)"
			  }
			}
			""";
	private static final String HERO_MAP = """
			{
			  "format": "wewar-map",
			  "formatVersion": 1,
			  "metadata": { "name": "Hero skills", "description": "", "authorId": "test", "tags": [] },
			  "world": { "width": 1024, "height": 1024, "gridSize": 32, "maxEntities": 8 },
			  "runtime": {
			    "tileset": "L",
			    "players": [
			      { "id": "p0", "name": "P0", "control": "computer", "race": 1, "x": 512, "y": 512 }
			    ]
			  },
			  "terrain": { "kind": "chunked-heightfield-v1", "chunkSize": 32, "defaultGround": "lordaeron.grass", "chunks": [] },
			  "placements": [
			    { "entityId": "hero", "kind": "unit", "templateId": "Hamg", "x": 512, "y": 512, "ownerFaction": "p0" }
			  ],
			  "spawnPoints": [],
			  "modes": [{ "id": "test", "config": {} }],
			  "logic": {
			    "kind": "lua-v1",
			    "source": "wewar.on('game_start',function() local h=wewar.units(0)[1].handle wewar.learn_skill(0,h,'AHbz',false) wewar.learn_skill(0,h,'AHab',false) wewar.learn_skill(0,h,'AHwe',false) wewar.learn_skill(0,h,'AHmt',false) end)"
			  }
			}
			""";

	private static Path gameDataPath;
	private static Path engineAssetsPath;

	@BeforeAll
	static void locateRealAssets() {
		final String gameData = System.getenv("WARSMASH_TEST_DATA_DIR");
		final String engineAssets = System.getenv("WARSMASH_ENGINE_ASSETS_DIR");
		Assumptions.assumeTrue((gameData != null) && (engineAssets != null), "real extracted assets were not supplied");
		gameDataPath = Path.of(gameData);
		engineAssetsPath = Path.of(engineAssets);
		ImageUtils.textureDecoder = AwtImageUtils.DECODER;
	}

	@Test
	void serverLuaCanScheduleAuthoritativeDamageAndEconomyChanges() throws Exception {
		final CompoundDataSource source = new CompoundDataSource(
				Arrays.asList(new FolderDataSource(gameDataPath), new FolderDataSource(engineAssetsPath)));
		final Queue<HeadlessSimulationEvent> scriptEvents = new ArrayDeque<>();
		try (HeadlessWarsmashSimulation simulation = HeadlessWarsmashSimulation.create(source, SCRIPTED_MAP, 5L,
				scriptEvents::add)) {
			final WeWarLuaRuntime scripts = WeWarLuaRuntime.create(new JsonReader().parse(SCRIPTED_MAP), simulation, 5L,
					scriptEvents);
			scripts.start();
			assertEquals(123, simulation.getSimulation().getPlayer(0).getGold());
			assertEquals(45, simulation.getSimulation().getPlayer(0).getLumber());
			final CUnit target = simulation.getSimulation().getUnits().get(1);
			final float startingLife = target.getLife();
			for (int index = 0; index < 2; index++) {
				simulation.tick();
				scripts.afterSimulationTick();
			}
			assertEquals(startingLife - 50, target.getLife(), 0.001f);
			assertTrue(simulation.drainEvents().stream().anyMatch(event -> event.getType() == HeadlessSimulationEvent.Type.SOUND));
		}
	}

	@Test
	void serverLuaStopsAnInfiniteCallbackAtTheInstructionBudget() throws Exception {
		final String map = SCRIPTED_MAP.replace(
				"local attacker, target\\nwewar.on('game_start', function()\\n local units=wewar.units()\\n attacker=units[1].handle\\n target=units[2].handle\\n wewar.set_resources(0,123,45)\\n wewar.after(2,function() wewar.damage(attacker,target,50) end)\\nend)",
				"wewar.on('tick',function() while true do end end)");
		final CompoundDataSource source = new CompoundDataSource(
				Arrays.asList(new FolderDataSource(gameDataPath), new FolderDataSource(engineAssetsPath)));
		final Queue<HeadlessSimulationEvent> scriptEvents = new ArrayDeque<>();
		try (HeadlessWarsmashSimulation simulation = HeadlessWarsmashSimulation.create(source, map, 9L,
				scriptEvents::add)) {
			final WeWarLuaRuntime scripts = WeWarLuaRuntime.create(new JsonReader().parse(map), simulation, 9L,
					scriptEvents);
			scripts.start();
			simulation.tick();
			final IllegalStateException failure = assertThrows(IllegalStateException.class,
					scripts::afterSimulationTick);
			assertTrue(failure.getMessage().contains("instruction budget"));
		}
	}

	@Test
	void heroSkillOrdersUseRegisteredAbilitiesAndCannotOverspendSkillPoints() throws Exception {
		final CompoundDataSource source = new CompoundDataSource(
				Arrays.asList(new FolderDataSource(gameDataPath), new FolderDataSource(engineAssetsPath)));
		final Queue<HeadlessSimulationEvent> scriptEvents = new ArrayDeque<>();
		try (HeadlessWarsmashSimulation simulation = HeadlessWarsmashSimulation.create(source, HERO_MAP, 12L,
				scriptEvents::add)) {
			final WeWarLuaRuntime scripts = WeWarLuaRuntime.create(new JsonReader().parse(HERO_MAP), simulation, 12L,
					scriptEvents);
			scripts.start();
			final CUnit hero = simulation.getSimulation().getUnits().get(0);
			assertEquals(0, hero.getHeroData().getSkillPoints());
			assertEquals(1, hero.getAbilityLevel(War3ID.fromString("AHbz")));
			assertEquals(0, hero.getAbilityLevel(War3ID.fromString("AHab")));
			assertEquals(0, hero.getAbilityLevel(War3ID.fromString("AHwe")));
			assertEquals(0, hero.getAbilityLevel(War3ID.fromString("AHmt")));
		}
	}
}
