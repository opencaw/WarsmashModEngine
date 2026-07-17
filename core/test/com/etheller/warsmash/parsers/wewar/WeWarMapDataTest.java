package com.etheller.warsmash.parsers.wewar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;

import org.junit.jupiter.api.Test;

import com.etheller.warsmash.datasources.InMemoryDataSource;
import com.etheller.warsmash.parsers.wewar.WeWarMapData.WeWarMapFormatException;

class WeWarMapDataTest {
	private static final String MAP_JSON = """
			{
			  "format": "wewar-map",
			  "formatVersion": 1,
			  "metadata": {
			    "name": "Adapter test",
			    "description": "Direct runtime map",
			    "authorId": "tester",
			    "tags": []
			  },
			  "world": {
			    "width": 256,
			    "height": 256,
			    "gridSize": 32,
			    "maxEntities": 32
			  },
			  "runtime": {
			    "tileset": "L",
			    "objectAliases": {
			      "unit.footman": "hfoo",
			      "tree.summer": "LTlt"
			    },
			    "players": [
			      { "id": "north", "name": "North", "control": "human", "x": 64, "y": 64 },
			      { "id": "south", "name": "South", "control": "computer", "x": 192, "y": 192 }
			    ]
			  },
			  "terrain": {
			    "kind": "chunked-heightfield-v1",
			    "chunkSize": 32,
			    "defaultGround": "lordaeron.grass",
			    "chunks": [{
			      "x": 0,
			      "y": 0,
			      "width": 2,
			      "height": 2,
			      "heights": [0, 0, 0, 0, 128, 0, 0, 0, 0],
			      "ground": ["lordaeron.grass", "lordaeron.dirt", "lordaeron.rock", "lordaeron.grass"],
			      "cliffs": [0, 0, 1, 1],
			      "pathing": [2, 8, 4, 0]
			    }]
			  },
			  "placements": [
			    { "entityId": "footman.1", "kind": "unit", "templateId": "unit.footman", "x": 64, "y": 64, "ownerFaction": "north" },
			    { "entityId": "tree.1", "kind": "destructable", "templateId": "tree.summer", "x": 192, "y": 192 }
			  ],
			  "spawnPoints": [{ "id": "spawn", "x": 64, "y": 64, "group": "test" }],
			  "modes": [{ "id": "test", "config": {} }],
			  "logic": { "kind": "declarative-v1", "rules": [] }
			}
			""";

	@Test
	void convertsCustomJsonDirectlyToRuntimeComponents() {
		final WeWarMapData map = WeWarMapData.fromJson(new InMemoryDataSource(new HashMap<>()), MAP_JSON);

		assertEquals("Adapter test", map.readMapInformation().getName());
		assertEquals(2, map.readMapInformation().getPlayers().size());
		assertEquals(3, map.readEnvironment().getMapSize()[0]);
		assertEquals(3, map.readEnvironment().getMapSize()[1]);
		assertEquals(8, map.readPathing().getSize()[0]);
		assertEquals(8, map.readPathing().getSize()[1]);
		assertEquals(2, map.readPathing().getPathing()[(1 * 8) + 1]);
		assertEquals(8, map.readPathing().getPathing()[(1 * 8) + 4]);
		assertEquals(3f, map.readEnvironment().getCorners()[1][1].getGroundHeight());
		assertEquals("hfoo", map.readUnits(map.readMapInformation()).getUnits().get(0).getId().asStringValue());
		assertEquals(0, map.readUnits(map.readMapInformation()).getUnits().get(0).getPlayer());
		assertEquals("LTlt", map.readDoodads(map.readMapInformation()).getDoodads().get(0).getId().asStringValue());
		assertTrue(map.has("wewar-map.json"));
		assertTrue(map.has("war3mapUnits.doo"));
		assertTrue(map.has("war3map.j"));
	}

	@Test
	void refusesDisplayNameFallbackForObjectTemplates() {
		final String invalid = MAP_JSON.replace("\"unit.footman\": \"hfoo\",", "")
				.replace("\"templateId\": \"unit.footman\"", "\"templateId\": \"Footman\"");
		assertThrows(WeWarMapFormatException.class,
				() -> WeWarMapData.fromJson(new InMemoryDataSource(new HashMap<>()), invalid));
	}
}
