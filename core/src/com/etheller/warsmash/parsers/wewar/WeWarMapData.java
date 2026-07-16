package com.etheller.warsmash.parsers.wewar;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.etheller.warsmash.datasources.CompoundDataSource;
import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.datasources.InMemoryDataSource;
import com.etheller.warsmash.parsers.w3x.War3MapData;
import com.etheller.warsmash.parsers.w3x.doo.Doodad;
import com.etheller.warsmash.parsers.w3x.doo.War3MapDoo;
import com.etheller.warsmash.parsers.w3x.objectdata.Warcraft3MapRuntimeObjectData;
import com.etheller.warsmash.parsers.w3x.unitsdoo.Unit;
import com.etheller.warsmash.parsers.w3x.unitsdoo.War3MapUnitsDoo;
import com.etheller.warsmash.parsers.w3x.w3e.Corner;
import com.etheller.warsmash.parsers.w3x.w3e.War3MapW3e;
import com.etheller.warsmash.parsers.w3x.w3i.Player;
import com.etheller.warsmash.parsers.w3x.w3i.War3MapW3i;
import com.etheller.warsmash.parsers.w3x.w3r.War3MapW3r;
import com.etheller.warsmash.parsers.w3x.wpm.War3MapWpm;
import com.etheller.warsmash.units.custom.WTS;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.environment.PathingGrid.PathingFlags;

/**
 * Direct adapter from the WeWar JSON map format to Warsmash runtime map data.
 * No W3X file and no MPQ archive are created at any point.
 *
 * <p>Terrain cells are Warcraft-sized 128 world-unit cells. Pathing values are
 * Warcraft pathing masks and are expanded to the engine's 32 world-unit grid.
 * Heights and water values are world Z units. Object templates resolve only
 * from explicit four-character rawcodes or {@code runtime.objectAliases}; no
 * display-name or fallback-label lookup is performed.
 */
public final class WeWarMapData implements War3MapData {
	public static final String FORMAT = "wewar-map";
	public static final int FORMAT_VERSION = 1;
	private static final int TERRAIN_CELL_SIZE = 128;
	private static final int PATHING_CELLS_PER_TERRAIN_CELL = 4;
	private static final short EDGE_PATHING = (short) (PathingFlags.UNWALKABLE | PathingFlags.UNFLYABLE
			| PathingFlags.UNBUILDABLE | PathingFlags.UNSWIMABLE | PathingFlags.BLOCKVISION);

	private final DataSource compoundDataSource;
	private DataSource dataSource;
	private final War3MapW3i information;
	private final War3MapW3e environment;
	private final War3MapWpm pathing;
	private final War3MapDoo doodads;
	private final War3MapUnitsDoo units;
	private final War3MapW3r regions;
	private final String sourceJson;
	private final List<String> unitEntityIds = new ArrayList<>();
	private final List<String> itemEntityIds = new ArrayList<>();
	private final List<String> destructableEntityIds = new ArrayList<>();
	private final Map<String, String> objectAliases;

	public static WeWarMapData fromJson(final DataSource gameDataSource, final String json) {
		if (gameDataSource == null) {
			throw new IllegalArgumentException("gameDataSource is required");
		}
		if ((json == null) || json.trim().isEmpty()) {
			throw new WeWarMapFormatException("map JSON is empty");
		}
		final JsonValue root;
		try {
			root = new JsonReader().parse(json);
		}
		catch (final RuntimeException exception) {
			throw new WeWarMapFormatException("invalid JSON", exception);
		}
		return new WeWarMapData(gameDataSource, json, root);
	}

	private WeWarMapData(final DataSource gameDataSource, final String sourceJson, final JsonValue root) {
		this.sourceJson = sourceJson;
		requireObject(root, "<root>");
		if (!FORMAT.equals(root.getString("format", ""))) {
			throw new WeWarMapFormatException("format must be " + FORMAT);
		}
		if (root.getInt("formatVersion", -1) != FORMAT_VERSION) {
			throw new WeWarMapFormatException("unsupported formatVersion");
		}

		final JsonValue metadata = requireObject(root.get("metadata"), "metadata");
		final JsonValue world = requireObject(root.get("world"), "world");
		final JsonValue runtime = optionalObject(root.get("runtime"), "runtime");
		final JsonValue terrain = requireObject(root.get("terrain"), "terrain");
		final int worldWidth = requirePositiveInt(world, "width", 256, 1_000_000, "world.width");
		final int worldHeight = requirePositiveInt(world, "height", 256, 1_000_000, "world.height");
		final int terrainWidth = divideRoundUp(worldWidth, TERRAIN_CELL_SIZE);
		final int terrainHeight = divideRoundUp(worldHeight, TERRAIN_CELL_SIZE);
		final int playableWidth = terrainWidth * TERRAIN_CELL_SIZE;
		final int playableHeight = terrainHeight * TERRAIN_CELL_SIZE;

		final char tileset = parseTileset(runtime);
		final Map<String, String> groundAliases = defaultGroundAliases(tileset);
		readStringMap(runtime == null ? null : runtime.get("groundAliases"), groundAliases, "runtime.groundAliases");
		final Map<String, String> objectAliases = new HashMap<>();
		readStringMap(runtime == null ? null : runtime.get("objectAliases"), objectAliases,
				"runtime.objectAliases");
		this.objectAliases = Collections.unmodifiableMap(new HashMap<>(objectAliases));
		final List<War3ID> groundTiles = readRawcodeList(runtime == null ? null : runtime.get("groundTiles"),
				defaultGroundTiles(tileset), "runtime.groundTiles", 16);
		for (final String aliasRawcode : groundAliases.values()) {
			addRawcodeIfAbsent(groundTiles, aliasRawcode, 16, "runtime.groundAliases");
		}
		final List<War3ID> cliffTiles = readRawcodeList(runtime == null ? null : runtime.get("cliffTiles"),
				defaultCliffTiles(tileset), "runtime.cliffTiles", 16);

		final String defaultGroundName = terrain.getString("defaultGround", "lordaeron.grass");
		final String defaultGroundRawcode = resolveGroundRawcode(defaultGroundName, groundAliases);
		addRawcodeIfAbsent(groundTiles, defaultGroundRawcode, 16, "terrain.defaultGround");
		final int defaultGroundIndex = indexOfRawcode(groundTiles, defaultGroundRawcode);

		this.information = createInformation(metadata, runtime, tileset, playableWidth, playableHeight);
		this.environment = createEnvironment(tileset, terrainWidth, terrainHeight, groundTiles, cliffTiles,
				defaultGroundIndex);
		this.pathing = createPathing(terrainWidth, terrainHeight);
		applyTerrainChunks(terrain, this.environment, this.pathing, groundTiles, groundAliases, terrainWidth,
				terrainHeight);
		sealTerrainEdges(this.environment, this.pathing);

		this.doodads = createDoodads(root.get("placements"), objectAliases, playableWidth, playableHeight,
				this.destructableEntityIds);
		this.units = createUnits(root.get("placements"), objectAliases, runtime, playableWidth, playableHeight,
				this.unitEntityIds, this.itemEntityIds);
		this.regions = createRegions();

		final Map<String, byte[]> virtualFiles = new LinkedHashMap<>();
		virtualFiles.put("wewar-map.json", sourceJson.getBytes(StandardCharsets.UTF_8));
		// The viewer uses this marker to decide whether to request the already decoded
		// units component from this provider.
		virtualFiles.put("war3mapUnits.doo", new byte[0]);
		final String script = createScript(metadata, runtime, this.information);
		virtualFiles.put("war3map.j", script.getBytes(StandardCharsets.UTF_8));
		virtualFiles.put("Scripts/war3map.j", script.getBytes(StandardCharsets.UTF_8));
		readTextResources(runtime == null ? null : runtime.get("resources"), virtualFiles);
		final InMemoryDataSource virtualDataSource = new InMemoryDataSource(virtualFiles);
		this.compoundDataSource = new CompoundDataSource(Arrays.asList(gameDataSource, virtualDataSource));
		this.dataSource = this.compoundDataSource;
	}

	public String getSourceJson() {
		return this.sourceJson;
	}

	/** Stable map entity ids in the exact order used by {@link #readUnits}. */
	public List<String> getUnitEntityIds() {
		return Collections.unmodifiableList(this.unitEntityIds);
	}

	public List<String> getItemEntityIds() {
		return Collections.unmodifiableList(this.itemEntityIds);
	}

	public List<String> getDestructableEntityIds() {
		return Collections.unmodifiableList(this.destructableEntityIds);
	}

	/** Resolves a map template id without any display-name or fallback lookup. */
	public String resolveUnitRawcode(final String templateId) {
		if ((templateId != null) && (templateId.length() == 4)) {
			return templateId;
		}
		return this.objectAliases.get(templateId);
	}

	@Override
	public War3MapW3i readMapInformation() {
		return this.information;
	}

	@Override
	public War3MapW3e readEnvironment() {
		return this.environment;
	}

	@Override
	public War3MapWpm readPathing() {
		return this.pathing;
	}

	@Override
	public War3MapDoo readDoodads(final War3MapW3i mapInformation) {
		return this.doodads;
	}

	@Override
	public War3MapUnitsDoo readUnits(final War3MapW3i mapInformation) {
		return this.units;
	}

	@Override
	public War3MapW3r readRegions() {
		return this.regions;
	}

	@Override
	public Warcraft3MapRuntimeObjectData readModifications() throws IOException {
		return Warcraft3MapRuntimeObjectData.load(this.dataSource, true);
	}

	@Override
	public Warcraft3MapRuntimeObjectData readModifications(final WTS preloadedWTS) throws IOException {
		return Warcraft3MapRuntimeObjectData.load(this.dataSource, true, preloadedWTS);
	}

	@Override
	public boolean isEditorPlacementAuthoritative() {
		return true;
	}

	@Override
	public DataSource getCompoundDataSource() {
		return this.compoundDataSource;
	}

	@Override
	public void setDataSource(final DataSource dataSource) {
		if (dataSource == null) {
			throw new IllegalArgumentException("dataSource is required");
		}
		this.dataSource = dataSource;
	}

	@Override
	public InputStream getResourceAsStream(final String filepath) throws IOException {
		return this.dataSource.getResourceAsStream(filepath);
	}

	@Override
	public File getFile(final String filepath) throws IOException {
		return this.dataSource.getFile(filepath);
	}

	@Override
	public File getDirectory(final String filepath) throws IOException {
		return this.dataSource.getDirectory(filepath);
	}

	@Override
	public ByteBuffer read(final String path) throws IOException {
		return this.dataSource.read(path);
	}

	@Override
	public boolean has(final String filepath) {
		return this.dataSource.has(filepath);
	}

	@Override
	public Collection<String> getListfile() {
		return this.dataSource.getListfile();
	}

	@Override
	public void close() throws IOException {
		this.compoundDataSource.close();
	}

	private static War3MapW3i createInformation(final JsonValue metadata, final JsonValue runtime, final char tileset,
			final int worldWidth, final int worldHeight) {
		try {
			final War3MapW3i result = new War3MapW3i(null);
			result.setVersion(25);
			result.setName(nonEmpty(metadata.getString("name", "Untitled WeWar map"), "metadata.name"));
			result.setAuthor(metadata.getString("authorId", "unknown"));
			result.setDescription(metadata.getString("description", ""));
			result.setRecommendedPlayers(runtime == null ? "" : runtime.getString("recommendedPlayers", ""));
			result.setFlags(runtime == null ? 0 : runtime.getLong("mapFlags", 0));
			result.setTileset(tileset);
			result.setCampaignBackground(-1);
			result.setGameDataSet(runtime == null ? 2 : runtime.getInt("gameDataSet", 2));
			result.setLoadingScreenModel("");
			result.setLoadingScreenText(metadata.getString("description", ""));
			result.setLoadingScreenTitle(metadata.getString("name", ""));
			result.setLoadingScreenSubtitle("");
			result.setPrologueScreenModel("");
			result.setPrologueScreenText("");
			result.setPrologueScreenTitle("");
			result.setPrologueScreenSubtitle("");
			result.getPlayableSize()[0] = worldWidth / TERRAIN_CELL_SIZE;
			result.getPlayableSize()[1] = worldHeight / TERRAIN_CELL_SIZE;
			final float[] cameraBounds = result.getCameraBounds();
			cameraBounds[0] = 0;
			cameraBounds[1] = worldWidth;
			cameraBounds[2] = worldHeight;
			cameraBounds[3] = 0;
			cameraBounds[4] = 0;
			cameraBounds[5] = worldHeight;
			cameraBounds[6] = worldWidth;
			cameraBounds[7] = 0;
			createPlayers(result, runtime, worldWidth, worldHeight);
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static void createPlayers(final War3MapW3i information, final JsonValue runtime, final int width,
			final int height) {
		final JsonValue playerValues = runtime == null ? null : runtime.get("players");
		if (playerValues != null) {
			requireArray(playerValues, "runtime.players");
			if ((playerValues.size < 1) || (playerValues.size > 24)) {
				throw new WeWarMapFormatException("runtime.players must contain 1 to 24 factions");
			}
			int index = 0;
			for (final JsonValue playerValue : playerValues) {
				requireObject(playerValue, "runtime.players[" + index + "]");
				final Player player = new Player();
				player.setId(index);
				player.setType("computer".equals(playerValue.getString("control", "human")) ? 2 : 1);
				player.setRace(playerValue.getInt("race", 1));
				player.setIsFixedStartPosition(1);
				player.setName(playerValue.getString("name", "Faction " + (index + 1)));
				player.getStartLocation()[0] = clamp(playerValue.getFloat("x", width / 2f), 0, width);
				player.getStartLocation()[1] = clamp(playerValue.getFloat("y", height / 2f), 0, height);
				information.getPlayers().add(player);
				index++;
			}
		}
		else {
			for (int index = 0; index < 2; index++) {
				final Player player = new Player();
				player.setId(index);
				player.setType(index == 0 ? 1 : 2);
				player.setRace(1);
				player.setIsFixedStartPosition(1);
				player.setName(index == 0 ? "Player" : "Computer");
				player.getStartLocation()[0] = width * (index == 0 ? 0.25f : 0.75f);
				player.getStartLocation()[1] = height * 0.5f;
				information.getPlayers().add(player);
			}
		}
	}

	private static War3MapW3e createEnvironment(final char tileset, final int terrainWidth, final int terrainHeight,
			final List<War3ID> groundTiles, final List<War3ID> cliffTiles, final int defaultGroundIndex) {
		try {
			final War3MapW3e result = new War3MapW3e(null);
			result.setVersion(11);
			result.setTileset(tileset);
			result.setHasCustomTileset(1);
			result.getGroundTiles().addAll(groundTiles);
			result.getCliffTiles().addAll(cliffTiles);
			result.getMapSize()[0] = terrainWidth + 1;
			result.getMapSize()[1] = terrainHeight + 1;
			result.getCenterOffset()[0] = 0;
			result.getCenterOffset()[1] = 0;
			final Corner[][] corners = new Corner[terrainHeight + 1][terrainWidth + 1];
			for (int y = 0; y <= terrainHeight; y++) {
				for (int x = 0; x <= terrainWidth; x++) {
					final Corner corner = new Corner();
					corner.setGroundHeight(2f);
					corner.setWaterHeight(0f);
					corner.setGroundTexture(defaultGroundIndex);
					corner.setGroundVariation((x + (y * 3)) & 0xF);
					corner.setCliffTexture(0);
					corner.setLayerHeight(0);
					corners[y][x] = corner;
				}
			}
			result.setCorners(corners);
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static War3MapWpm createPathing(final int terrainWidth, final int terrainHeight) {
		try {
			final War3MapWpm result = new War3MapWpm(null);
			result.setVersion(0);
			result.getSize()[0] = terrainWidth * PATHING_CELLS_PER_TERRAIN_CELL;
			result.getSize()[1] = terrainHeight * PATHING_CELLS_PER_TERRAIN_CELL;
			result.setPathing(new short[result.getSize()[0] * result.getSize()[1]]);
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static void applyTerrainChunks(final JsonValue terrain, final War3MapW3e environment,
			final War3MapWpm pathing, final List<War3ID> groundTiles, final Map<String, String> groundAliases,
			final int terrainWidth, final int terrainHeight) {
		final JsonValue chunks = terrain.get("chunks");
		if (chunks == null) {
			return;
		}
		requireArray(chunks, "terrain.chunks");
		int chunkIndex = 0;
		for (final JsonValue chunk : chunks) {
			final String path = "terrain.chunks[" + chunkIndex + "]";
			requireObject(chunk, path);
			final int startX = requirePositiveInt(chunk, "x", 0, terrainWidth - 1, path + ".x");
			final int startY = requirePositiveInt(chunk, "y", 0, terrainHeight - 1, path + ".y");
			final int width = requirePositiveInt(chunk, "width", 1, 128, path + ".width");
			final int height = requirePositiveInt(chunk, "height", 1, 128, path + ".height");
			if (((startX + width) > terrainWidth) || ((startY + height) > terrainHeight)) {
				throw new WeWarMapFormatException(path + " exceeds terrain bounds");
			}
			applyChunkHeights(chunk.get("heights"), environment.getCorners(), startX, startY, width, height, path);
			applyChunkGround(chunk.get("ground"), environment.getCorners(), groundTiles, groundAliases, startX,
					startY, width, height, path);
			applyChunkCliffs(chunk.get("cliffs"), environment.getCorners(), startX, startY, width, height, path);
			applyChunkWater(chunk.get("water"), environment.getCorners(), startX, startY, width, height, path);
			applyChunkPathing(chunk.get("pathing"), pathing, startX, startY, width, height, path);
			chunkIndex++;
		}
	}

	private static void applyChunkHeights(final JsonValue values, final Corner[][] corners, final int startX,
			final int startY, final int width, final int height, final String path) {
		if (values == null) {
			return;
		}
		requireArraySize(values, (width + 1) * (height + 1), path + ".heights");
		for (int y = 0; y <= height; y++) {
			for (int x = 0; x <= width; x++) {
				final float worldHeight = values.get((y * (width + 1)) + x).asFloat();
				if (!Float.isFinite(worldHeight)) {
					throw new WeWarMapFormatException(path + ".heights contains a non-finite value");
				}
				corners[startY + y][startX + x].setGroundHeight(2f + (worldHeight / 128f));
			}
		}
	}

	private static void applyChunkGround(final JsonValue values, final Corner[][] corners,
			final List<War3ID> groundTiles, final Map<String, String> groundAliases, final int startX, final int startY,
			final int width, final int height, final String path) {
		if (values == null) {
			return;
		}
		requireArraySize(values, width * height, path + ".ground");
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				final String tileName = values.get((y * width) + x).asString();
				final String rawcode = resolveGroundRawcode(tileName, groundAliases);
				final int tileIndex = indexOfRawcode(groundTiles, rawcode);
				if (tileIndex < 0) {
					throw new WeWarMapFormatException(path + ".ground uses undeclared tile " + rawcode);
				}
				corners[startY + y][startX + x].setGroundTexture(tileIndex);
			}
		}
	}

	private static void applyChunkCliffs(final JsonValue values, final Corner[][] corners, final int startX,
			final int startY, final int width, final int height, final String path) {
		if (values == null) {
			return;
		}
		requireArraySize(values, width * height, path + ".cliffs");
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				final int layer = values.get((y * width) + x).asInt();
				if ((layer < 0) || (layer > 15)) {
					throw new WeWarMapFormatException(path + ".cliffs values must be 0 to 15");
				}
				corners[startY + y][startX + x].setLayerHeight(layer);
			}
		}
	}

	private static void applyChunkWater(final JsonValue values, final Corner[][] corners, final int startX,
			final int startY, final int width, final int height, final String path) {
		if (values == null) {
			return;
		}
		requireArraySize(values, width * height, path + ".water");
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				final float waterHeight = values.get((y * width) + x).asFloat();
				final Corner corner = corners[startY + y][startX + x];
				corner.setWaterHeight(waterHeight / 128f);
				corner.setWater(0x40);
			}
		}
	}

	private static void applyChunkPathing(final JsonValue values, final War3MapWpm pathing, final int startX,
			final int startY, final int width, final int height, final String path) {
		if (values == null) {
			return;
		}
		requireArraySize(values, width * height, path + ".pathing");
		final int pathingWidth = pathing.getSize()[0];
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				final int mask = values.get((y * width) + x).asInt();
				if ((mask < 0) || (mask > 255)) {
					throw new WeWarMapFormatException(path + ".pathing values must be 0 to 255");
				}
				for (int subY = 0; subY < PATHING_CELLS_PER_TERRAIN_CELL; subY++) {
					for (int subX = 0; subX < PATHING_CELLS_PER_TERRAIN_CELL; subX++) {
						final int pathX = ((startX + x) * PATHING_CELLS_PER_TERRAIN_CELL) + subX;
						final int pathY = ((startY + y) * PATHING_CELLS_PER_TERRAIN_CELL) + subY;
						pathing.getPathing()[(pathY * pathingWidth) + pathX] = (short) mask;
					}
				}
			}
		}
	}

	private static void sealTerrainEdges(final War3MapW3e environment, final War3MapWpm pathing) {
		final Corner[][] corners = environment.getCorners();
		for (int y = 0; y < corners.length; y++) {
			for (int x = 0; x < corners[y].length; x++) {
				if ((x == 0) || (y == 0) || (x == (corners[y].length - 1)) || (y == (corners.length - 1))) {
					corners[y][x].setMapEdge(0x4000);
					corners[y][x].setBoundary(0x80);
				}
			}
		}
		final int width = pathing.getSize()[0];
		final int height = pathing.getSize()[1];
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				if ((x == 0) || (y == 0) || (x == (width - 1)) || (y == (height - 1))) {
					pathing.getPathing()[(y * width) + x] |= EDGE_PATHING;
				}
			}
		}
	}

	private static War3MapDoo createDoodads(final JsonValue placements, final Map<String, String> objectAliases,
			final int worldWidth, final int worldHeight, final List<String> destructableEntityIds) {
		try {
			final War3MapDoo result = new War3MapDoo(null, null);
			result.setVersion(8);
			if (placements == null) {
				return result;
			}
			requireArray(placements, "placements");
			int index = 0;
			for (final JsonValue placement : placements) {
				requireObject(placement, "placements[" + index + "]");
				final String kind = placement.getString("kind", "unit");
				if ("doodad".equals(kind) || "destructable".equals(kind)) {
					final Doodad doodad = new Doodad();
					doodad.setId(resolveObjectRawcode(placement, objectAliases, index));
					doodad.setVariation(placement.getInt("variation", 0));
					doodad.getLocation()[0] = boundedPlacementCoordinate(placement, "x", worldWidth, index);
					doodad.getLocation()[1] = boundedPlacementCoordinate(placement, "y", worldHeight, index);
					doodad.getLocation()[2] = placement.getFloat("z", 0);
					doodad.setAngle(placement.getFloat("facing", 0));
					final float scale = positiveFloat(placement.getFloat("scale", 1), "placements[" + index + "].scale");
					doodad.getScale()[0] = scale;
					doodad.getScale()[1] = scale;
					doodad.getScale()[2] = scale;
					doodad.setFlags((short) 0x2);
					doodad.setLife((short) clamp(placement.getInt("lifePercent", 100), 0, 100));
					doodad.setEditorId(index + 1);
					result.getDoodads().add(doodad);
					if ("destructable".equals(kind)) {
						destructableEntityIds.add(placement.getString("entityId", "placement." + index));
					}
				}
				index++;
			}
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static War3MapUnitsDoo createUnits(final JsonValue placements, final Map<String, String> objectAliases,
			final JsonValue runtime, final int worldWidth, final int worldHeight, final List<String> unitEntityIds,
			final List<String> itemEntityIds) {
		try {
			final War3MapUnitsDoo result = new War3MapUnitsDoo(null, null);
			result.setVersion(8);
			if (placements == null) {
				return result;
			}
			requireArray(placements, "placements");
			final Map<String, Integer> factions = factionSlots(runtime);
			int index = 0;
			for (final JsonValue placement : placements) {
				requireObject(placement, "placements[" + index + "]");
				final String kind = placement.getString("kind", "unit");
				if ("unit".equals(kind) || "item".equals(kind)) {
					final Unit unit = new Unit();
					unit.setId(resolveObjectRawcode(placement, objectAliases, index));
					unit.setVariation(placement.getInt("variation", 0));
					unit.getLocation()[0] = boundedPlacementCoordinate(placement, "x", worldWidth, index);
					unit.getLocation()[1] = boundedPlacementCoordinate(placement, "y", worldHeight, index);
					unit.getLocation()[2] = placement.getFloat("z", 0);
					unit.setAngle(placement.getFloat("facing", 0));
					final float scale = positiveFloat(placement.getFloat("scale", 1), "placements[" + index + "].scale");
					unit.getScale()[0] = scale;
					unit.getScale()[1] = scale;
					unit.getScale()[2] = scale;
					unit.setFlags((short) 0);
					unit.setPlayer("item".equals(kind) ? -1 : resolvePlayerIndex(placement, factions));
					unit.setHitpoints(placement.getInt("lifePercent", -1));
					unit.setMana(placement.getInt("mana", -1));
					unit.setGoldAmount(placement.getInt("goldAmount", 0));
					unit.setTargetAcquisition(placement.getFloat("acquisitionRange", -1));
					unit.setHeroLevel(placement.getInt("heroLevel", 1));
					unit.setRandomFlag(0);
					unit.setCustomTeamColor(placement.getInt("teamColor", -1));
					unit.setCreationNumber(index + 1);
					result.getUnits().add(unit);
					if ("unit".equals(kind)) {
						unitEntityIds.add(placement.getString("entityId", "placement." + index));
					}
					else {
						itemEntityIds.add(placement.getString("entityId", "placement." + index));
					}
				}
				index++;
			}
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static War3MapW3r createRegions() {
		try {
			final War3MapW3r result = new War3MapW3r(null);
			result.setVersion(5);
			return result;
		}
		catch (final IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static String createScript(final JsonValue metadata, final JsonValue runtime,
			final War3MapW3i information) {
		if (runtime != null) {
			final String explicitScript = runtime.getString("jass", null);
			if ((explicitScript != null) && !explicitScript.trim().isEmpty()) {
				return explicitScript;
			}
		}
		final String name = escapeJass(metadata.getString("name", "WeWar map"));
		final StringBuilder script = new StringBuilder();
		script.append("function config takes nothing returns nothing\n");
		script.append("    call SetMapName(\"").append(name).append("\")\n");
		script.append("    call SetPlayers(").append(information.getPlayers().size()).append(")\n");
		script.append("    call SetTeams(").append(information.getPlayers().size()).append(")\n");
		script.append("    call SetGamePlacement(MAP_PLACEMENT_USE_MAP_SETTINGS)\n");
		for (int index = 0; index < information.getPlayers().size(); index++) {
			final Player player = information.getPlayers().get(index);
			script.append("    call DefineStartLocation(").append(index).append(", ")
					.append(player.getStartLocation()[0]).append(", ").append(player.getStartLocation()[1])
					.append(")\n");
			script.append("    call SetPlayerStartLocation(Player(").append(index).append("), ").append(index)
					.append(")\n");
			script.append("    call ForcePlayerStartLocation(Player(").append(index).append("), ").append(index)
					.append(")\n");
			script.append("    call SetPlayerColor(Player(").append(index).append("), ConvertPlayerColor(")
					.append(index).append("))\n");
			script.append("    call SetPlayerRacePreference(Player(").append(index).append("), RACE_PREF_HUMAN)\n");
			script.append("    call SetPlayerRaceSelectable(Player(").append(index).append("), true)\n");
			script.append("    call SetPlayerController(Player(").append(index).append("), ")
					.append(player.getType() == 2 ? "MAP_CONTROL_COMPUTER" : "MAP_CONTROL_USER").append(")\n");
			script.append("    call SetPlayerTeam(Player(").append(index).append("), ").append(index).append(")\n");
		}
		script.append("endfunction\n\n");
		script.append("function main takes nothing returns nothing\n");
		script.append("    call SetCameraBounds(0.0 + GetCameraMargin(CAMERA_MARGIN_LEFT), 0.0 + GetCameraMargin(CAMERA_MARGIN_BOTTOM), ")
				.append(information.getPlayableSize()[0] * TERRAIN_CELL_SIZE)
				.append(" - GetCameraMargin(CAMERA_MARGIN_RIGHT), ")
				.append(information.getPlayableSize()[1] * TERRAIN_CELL_SIZE)
				.append(" - GetCameraMargin(CAMERA_MARGIN_TOP), 0.0 + GetCameraMargin(CAMERA_MARGIN_LEFT), ")
				.append(information.getPlayableSize()[1] * TERRAIN_CELL_SIZE)
				.append(" - GetCameraMargin(CAMERA_MARGIN_TOP), ")
				.append(information.getPlayableSize()[0] * TERRAIN_CELL_SIZE)
				.append(" - GetCameraMargin(CAMERA_MARGIN_RIGHT), 0.0 + GetCameraMargin(CAMERA_MARGIN_BOTTOM))\n");
		script.append("    call SetDayNightModels(\"Environment\\\\DNC\\\\DNCLordaeron\\\\DNCLordaeronTerrain\\\\DNCLordaeronTerrain.mdl\", \"Environment\\\\DNC\\\\DNCLordaeron\\\\DNCLordaeronUnit\\\\DNCLordaeronUnit.mdl\")\n");
		script.append("    call SetAmbientDaySound(\"LordaeronSummerDay\")\n");
		script.append("    call SetAmbientNightSound(\"LordaeronSummerNight\")\n");
		script.append("    call SetMapMusic(\"Music\", true, 0)\n");
		script.append("    call InitBlizzard()\n");
		script.append("endfunction\n");
		return script.toString();
	}

	private static void readTextResources(final JsonValue resources, final Map<String, byte[]> files) {
		if (resources == null) {
			return;
		}
		requireObject(resources, "runtime.resources");
		for (JsonValue resource = resources.child; resource != null; resource = resource.next) {
			if (!resource.isString()) {
				throw new WeWarMapFormatException("runtime.resources." + resource.name + " must be text");
			}
			files.put(resource.name, resource.asString().getBytes(StandardCharsets.UTF_8));
		}
	}

	private static Map<String, Integer> factionSlots(final JsonValue runtime) {
		final Map<String, Integer> result = new HashMap<>();
		if (runtime == null) {
			return result;
		}
		final JsonValue players = runtime.get("players");
		if (players == null) {
			return result;
		}
		int index = 0;
		for (final JsonValue player : players) {
			result.put(player.getString("id", "player." + index), index);
			index++;
		}
		return result;
	}

	private static int resolvePlayerIndex(final JsonValue placement, final Map<String, Integer> factions) {
		if (placement.has("playerIndex")) {
			final int value = placement.getInt("playerIndex");
			if ((value < 0) || (value > 27)) {
				throw new WeWarMapFormatException(placement.trace() + ".playerIndex must be 0 to 27");
			}
			return value;
		}
		final String faction = placement.getString("ownerFaction", null);
		if (faction == null) {
			return 15;
		}
		final Integer slot = factions.get(faction);
		if (slot == null) {
			throw new WeWarMapFormatException("ownerFaction has no runtime.players entry: " + faction);
		}
		return slot;
	}

	private static War3ID resolveObjectRawcode(final JsonValue placement, final Map<String, String> aliases,
			final int index) {
		final String templateId = nonEmpty(placement.getString("templateId", ""),
				"placements[" + index + "].templateId");
		final String rawcode = aliases.containsKey(templateId) ? aliases.get(templateId) : templateId;
		return rawcode(rawcode, "placements[" + index + "].templateId");
	}

	private static float boundedPlacementCoordinate(final JsonValue placement, final String key, final float maximum,
			final int index) {
		final float value = placement.getFloat(key, Float.NaN);
		if (!Float.isFinite(value) || (value < 0) || (value > maximum)) {
			throw new WeWarMapFormatException("placements[" + index + "]." + key + " is outside the world");
		}
		return value;
	}

	private static int requirePositiveInt(final JsonValue object, final String key, final int minimum,
			final int maximum, final String path) {
		if (!object.has(key)) {
			throw new WeWarMapFormatException(path + " is required");
		}
		final int value = object.getInt(key);
		if ((value < minimum) || (value > maximum)) {
			throw new WeWarMapFormatException(path + " must be " + minimum + " to " + maximum);
		}
		return value;
	}

	private static JsonValue requireObject(final JsonValue value, final String path) {
		if ((value == null) || !value.isObject()) {
			throw new WeWarMapFormatException(path + " must be an object");
		}
		return value;
	}

	private static JsonValue optionalObject(final JsonValue value, final String path) {
		if (value == null) {
			return null;
		}
		return requireObject(value, path);
	}

	private static void requireArray(final JsonValue value, final String path) {
		if ((value == null) || !value.isArray()) {
			throw new WeWarMapFormatException(path + " must be an array");
		}
	}

	private static void requireArraySize(final JsonValue value, final int size, final String path) {
		requireArray(value, path);
		if (value.size != size) {
			throw new WeWarMapFormatException(path + " must contain exactly " + size + " values");
		}
	}

	private static char parseTileset(final JsonValue runtime) {
		final String value = runtime == null ? "L" : runtime.getString("tileset", "L");
		if (value.length() != 1) {
			throw new WeWarMapFormatException("runtime.tileset must be one character");
		}
		return value.charAt(0);
	}

	private static List<String> defaultGroundTiles(final char tileset) {
		if (tileset == 'L') {
			return Arrays.asList("Ldrt", "Ldro", "Ldrg", "Lrok", "Lgrs");
		}
		throw new WeWarMapFormatException("runtime.groundTiles is required for tileset " + tileset);
	}

	private static List<String> defaultCliffTiles(final char tileset) {
		if (tileset == 'L') {
			return Arrays.asList("CLdi", "CLgr");
		}
		throw new WeWarMapFormatException("runtime.cliffTiles is required for tileset " + tileset);
	}

	private static Map<String, String> defaultGroundAliases(final char tileset) {
		final Map<String, String> aliases = new HashMap<>();
		if (tileset == 'L') {
			aliases.put("lordaeron.dirt", "Ldrt");
			aliases.put("lordaeron.rough-dirt", "Ldro");
			aliases.put("lordaeron.grassy-dirt", "Ldrg");
			aliases.put("lordaeron.rock", "Lrok");
			aliases.put("lordaeron.grass", "Lgrs");
		}
		return aliases;
	}

	private static List<War3ID> readRawcodeList(final JsonValue values, final List<String> defaults,
			final String path, final int maximum) {
		final List<War3ID> result = new ArrayList<>();
		if (values == null) {
			for (final String value : defaults) {
				result.add(rawcode(value, path));
			}
			return result;
		}
		requireArray(values, path);
		if ((values.size < 1) || (values.size > maximum)) {
			throw new WeWarMapFormatException(path + " must contain 1 to " + maximum + " rawcodes");
		}
		for (final JsonValue value : values) {
			result.add(rawcode(value.asString(), path));
		}
		return result;
	}

	private static void readStringMap(final JsonValue value, final Map<String, String> target, final String path) {
		if (value == null) {
			return;
		}
		requireObject(value, path);
		for (JsonValue entry = value.child; entry != null; entry = entry.next) {
			if (!entry.isString()) {
				throw new WeWarMapFormatException(path + "." + entry.name + " must be a string");
			}
			target.put(entry.name, entry.asString());
		}
	}

	private static void addRawcodeIfAbsent(final List<War3ID> values, final String rawcode, final int maximum,
			final String path) {
		if (indexOfRawcode(values, rawcode) >= 0) {
			return;
		}
		if (values.size() >= maximum) {
			throw new WeWarMapFormatException(path + " exceeds " + maximum + " terrain tiles");
		}
		values.add(rawcode(rawcode, path));
	}

	private static int indexOfRawcode(final List<War3ID> values, final String rawcode) {
		for (int index = 0; index < values.size(); index++) {
			if (values.get(index).asStringValue().equals(rawcode)) {
				return index;
			}
		}
		return -1;
	}

	private static String resolveGroundRawcode(final String value, final Map<String, String> aliases) {
		final String result = aliases.containsKey(value) ? aliases.get(value) : value;
		rawcode(result, "terrain ground tile");
		return result;
	}

	private static War3ID rawcode(final String value, final String path) {
		if ((value == null) || (value.length() != 4)) {
			throw new WeWarMapFormatException(path + " must resolve to an explicit four-character rawcode");
		}
		return War3ID.fromString(value);
	}

	private static int divideRoundUp(final int value, final int divisor) {
		return (value + divisor - 1) / divisor;
	}

	private static String nonEmpty(final String value, final String path) {
		if ((value == null) || value.trim().isEmpty()) {
			throw new WeWarMapFormatException(path + " must not be empty");
		}
		return value;
	}

	private static float positiveFloat(final float value, final String path) {
		if (!Float.isFinite(value) || (value <= 0)) {
			throw new WeWarMapFormatException(path + " must be a positive finite number");
		}
		return value;
	}

	private static int clamp(final int value, final int minimum, final int maximum) {
		return Math.max(minimum, Math.min(maximum, value));
	}

	private static float clamp(final float value, final float minimum, final float maximum) {
		return Math.max(minimum, Math.min(maximum, value));
	}

	private static String escapeJass(final String value) {
		return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", " ").replace("\n", " ");
	}

	public static final class WeWarMapFormatException extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;

		public WeWarMapFormatException(final String message) {
			super(message);
		}

		public WeWarMapFormatException(final String message, final Throwable cause) {
			super(message, cause);
		}
	}
}
