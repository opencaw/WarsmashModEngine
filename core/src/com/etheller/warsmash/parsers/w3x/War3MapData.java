package com.etheller.warsmash.parsers.w3x;

import java.io.IOException;

import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.parsers.w3x.doo.War3MapDoo;
import com.etheller.warsmash.parsers.w3x.objectdata.Warcraft3MapRuntimeObjectData;
import com.etheller.warsmash.parsers.w3x.unitsdoo.War3MapUnitsDoo;
import com.etheller.warsmash.parsers.w3x.w3e.War3MapW3e;
import com.etheller.warsmash.parsers.w3x.w3i.War3MapW3i;
import com.etheller.warsmash.parsers.w3x.w3r.War3MapW3r;
import com.etheller.warsmash.parsers.w3x.wpm.War3MapWpm;
import com.etheller.warsmash.units.custom.WTS;

/**
 * Runtime map input consumed by the renderer and simulation loader.
 *
 * <p>The original implementation was coupled to {@link War3Map}, which means
 * every caller had to package its map as W3X/MPQ even though the loader only
 * needs the decoded map components and an asset data source. Implementations
 * may now supply those components directly. W3X remains supported through
 * {@link War3Map}; custom formats do not need to synthesize an archive.
 */
public interface War3MapData extends DataSource {
	War3MapW3i readMapInformation() throws IOException;

	War3MapW3e readEnvironment() throws IOException;

	War3MapWpm readPathing() throws IOException;

	War3MapDoo readDoodads(War3MapW3i mapInformation) throws IOException;

	War3MapUnitsDoo readUnits(War3MapW3i mapInformation) throws IOException;

	War3MapW3r readRegions() throws IOException;

	Warcraft3MapRuntimeObjectData readModifications() throws IOException;

	Warcraft3MapRuntimeObjectData readModifications(WTS preloadedWTS) throws IOException;

	/**
	 * Whether decoded editor placements are the authoritative bootstrap source.
	 * Legacy W3X maps normally create gameplay units from their script instead.
	 */
	default boolean isEditorPlacementAuthoritative() {
		return false;
	}

	DataSource getCompoundDataSource();

	void setDataSource(DataSource dataSource);
}
