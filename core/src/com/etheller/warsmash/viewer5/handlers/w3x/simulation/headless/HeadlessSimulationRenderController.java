package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.math.Vector3;
import com.etheller.warsmash.util.RgbaImage;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.TextTag;
import com.etheller.warsmash.viewer5.handlers.w3x.environment.PathingGrid.RemovablePathingMapInstance;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CItem;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CWidget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityTarget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttackInstant;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttackListener;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttackMissile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAbilityCollisionProjectileListener;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAbilityProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAbilityProjectileListener;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAttackProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CAttackProjectileMissile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CCollisionProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CJassProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CPsuedoProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent.Type;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.trigger.enumtypes.CEffectType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.SimulationRenderComponent;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.SimulationRenderComponentLightning;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.SimulationRenderComponentModel;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.SimulationRenderController;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.TextTagConfigType;

/**
 * Render-independent bridge for an authoritative {@link CSimulation}. Gameplay
 * objects and projectiles remain native Warsmash simulation objects; visual and
 * audio side effects are emitted as ordered, tick-stamped events for clients.
 */
public final class HeadlessSimulationRenderController implements SimulationRenderController {
	@FunctionalInterface
	public interface PathingImageResolver {
		RgbaImage resolve(War3ID rawcode);
	}

	public interface TerrainSampler {
		TerrainSampler FLAT = new TerrainSampler() {
			@Override
			public float getGroundHeight(final float x, final float y) {
				return 0;
			}

			@Override
			public int getLayerHeight(final float x, final float y) {
				return 0;
			}

			@Override
			public boolean isRomp(final float x, final float y) {
				return false;
			}

			@Override
			public boolean isWater(final float x, final float y) {
				return false;
			}
		};

		float getGroundHeight(float x, float y);

		int getLayerHeight(float x, float y);

		boolean isRomp(float x, float y);

		boolean isWater(float x, float y);
	}

	private static final PathingImageResolver NO_PATHING_IMAGE = rawcode -> null;
	private static final int BUILTIN_TEXT_TAG_HANDLE_ID = -1;
	private static final float DEFAULT_TEXT_TAG_HEIGHT = 0.024f;

	private final HeadlessSimulationEventEmitter emitter;
	private final TerrainSampler terrainSampler;
	private final PathingImageResolver buildingPathingResolver;
	private final PathingImageResolver destructablePathingResolver;
	private final PathingImageResolver destructableDeathPathingResolver;
	private final Map<CUnit, float[]> unitVertexColors = new IdentityHashMap<>();
	private final List<TextTag> textTags = new ArrayList<>();
	private CSimulation simulation;
	private int nextTextTagHandleId;

	public HeadlessSimulationRenderController(final HeadlessSimulationEventListener listener) {
		this(listener, TerrainSampler.FLAT, NO_PATHING_IMAGE, NO_PATHING_IMAGE, NO_PATHING_IMAGE);
	}

	public HeadlessSimulationRenderController(final HeadlessSimulationEventListener listener,
			final TerrainSampler terrainSampler, final PathingImageResolver buildingPathingResolver,
			final PathingImageResolver destructablePathingResolver,
			final PathingImageResolver destructableDeathPathingResolver) {
		this.emitter = new HeadlessSimulationEventEmitter(listener);
		this.terrainSampler = terrainSampler == null ? TerrainSampler.FLAT : terrainSampler;
		this.buildingPathingResolver = resolverOrEmpty(buildingPathingResolver);
		this.destructablePathingResolver = resolverOrEmpty(destructablePathingResolver);
		this.destructableDeathPathingResolver = resolverOrEmpty(destructableDeathPathingResolver);
	}

	public void attachSimulation(final CSimulation simulation) {
		if ((this.simulation != null) && (this.simulation != simulation)) {
			throw new IllegalStateException("Headless render controller cannot be shared by simulations");
		}
		this.simulation = simulation;
		this.emitter.attach(simulation);
	}

	public List<TextTag> getTextTags() {
		return Collections.unmodifiableList(this.textTags);
	}

	void updateTextTags(final float deltaTime) {
		final Iterator<TextTag> iterator = this.textTags.iterator();
		while (iterator.hasNext()) {
			if (iterator.next().update(deltaTime)) {
				iterator.remove();
			}
		}
	}

	void emitCommandError(final int playerIndex, final String message) {
		this.emitter.emit(Type.COMMAND_ERROR, playerIndex, 0, null, 0, 0, 0, 0, 0, safe(message));
	}

	void emitUpgradeComplete(final int playerIndex, final War3ID rawcode, final int level) {
		this.emitter.emit(Type.UPGRADE_COMPLETE, playerIndex, 0, rawcode, 0, 0, 0, level, 0, "complete");
	}

	@Override
	public CAttackProjectile createAttackProjectile(final CSimulation simulation, final float launchX,
			final float launchY, final float launchFacing, final CUnit source, final CUnitAttackMissile attack,
			final AbilityTarget target, final float damage, final int bounceIndex,
			final CUnitAttackListener attackListener) {
		attachSimulation(simulation);
		final float[] launch = projectileLaunch(simulation, source, launchX, launchY, launchFacing);
		final CAttackProjectile projectile = new CAttackProjectileMissile(launch[0], launch[1],
				attack.getProjectileSpeed(), target, source, damage, attack, bounceIndex, attackListener);
		emitProjectile(source, target, source.getTypeId(), launch, attack.getProjectileSpeed(),
				"attack;art=" + safe(attack.getProjectileArt()) + ";arc=" + attack.getProjectileArc() + ";damage="
						+ damage + ";bounce=" + bounceIndex);
		return projectile;
	}

	@Override
	public CAbilityProjectile createProjectile(final CSimulation simulation, final float launchX, final float launchY,
			final float launchFacing, final float speed, final boolean homing, final CUnit source,
			final War3ID spellAlias, final AbilityTarget target,
			final CAbilityProjectileListener projectileListener) {
		attachSimulation(simulation);
		final float[] launch = projectileLaunch(simulation, source, launchX, launchY, launchFacing);
		final CAbilityProjectile projectile = new CAbilityProjectile(launch[0], launch[1], speed, target, homing,
				source, projectileListener);
		emitProjectile(source, target, spellAlias, launch, speed, "ability;homing=" + homing);
		return projectile;
	}

	@Override
	public CJassProjectile createJassProjectile(final CSimulation simulation, final float launchX, final float launchY,
			final float launchFacing, final float speed, final boolean homing, final CUnit source,
			final War3ID spellAlias, final AbilityTarget target) {
		attachSimulation(simulation);
		final float[] launch = projectileLaunch(simulation, source, launchX, launchY, launchFacing);
		final CJassProjectile projectile = new CJassProjectile(launch[0], launch[1], speed, target, homing, source);
		emitProjectile(source, target, spellAlias, launch, speed, "script;homing=" + homing);
		return projectile;
	}

	@Override
	public CCollisionProjectile createCollisionProjectile(final CSimulation simulation, final float launchX,
			final float launchY, final float launchFacing, final float projectileSpeed, final boolean homing,
			final CUnit source, final War3ID spellAlias, final AbilityTarget target, final int maxHits,
			final int hitsPerTarget, final float startingRadius, final float finalRadius,
			final float collisionInterval, final CAbilityCollisionProjectileListener projectileListener,
			final boolean provideCounts) {
		attachSimulation(simulation);
		final float[] launch = projectileLaunch(simulation, source, launchX, launchY, launchFacing);
		final CCollisionProjectile projectile = new CCollisionProjectile(launch[0], launch[1], projectileSpeed, target,
				homing, source, maxHits, hitsPerTarget, startingRadius, finalRadius, collisionInterval,
				projectileListener, provideCounts);
		emitProjectile(source, target, spellAlias, launch, projectileSpeed,
				"collision;homing=" + homing + ";maxHits=" + maxHits + ";hitsPerTarget=" + hitsPerTarget
						+ ";radius=" + startingRadius + ':' + finalRadius);
		return projectile;
	}

	@Override
	public CPsuedoProjectile createPseudoProjectile(final CSimulation simulation, final float launchX,
			final float launchY, final float launchFacing, final float projectileSpeed,
			final float projectileStepInterval, final int projectileArtSkip, final boolean homing, final CUnit source,
			final War3ID spellAlias, final CEffectType effectType, final int effectArtIndex, final AbilityTarget target,
			final int maxHits, final int hitsPerTarget, final float startingRadius, final float finalRadius,
			final CAbilityCollisionProjectileListener projectileListener, final boolean provideCounts) {
		attachSimulation(simulation);
		final float[] launch = projectileLaunch(simulation, source, launchX, launchY, launchFacing);
		final CPsuedoProjectile projectile = new CPsuedoProjectile(launch[0], launch[1], projectileSpeed,
				projectileStepInterval, projectileArtSkip, target, homing, source, spellAlias, effectType, effectArtIndex,
				maxHits, hitsPerTarget, startingRadius, finalRadius, projectileListener, provideCounts);
		emitProjectile(source, target, spellAlias, launch, projectileSpeed,
				"pseudo;homing=" + homing + ";effect=" + effectType + ";effectIndex=" + effectArtIndex);
		return projectile;
	}

	@Override
	public SimulationRenderComponentLightning createLightning(final CSimulation simulation, final War3ID lightningId,
			final CUnit source, final CUnit target) {
		return createLightning(simulation, lightningId, source, target, null);
	}

	@Override
	public SimulationRenderComponentLightning createLightning(final CSimulation simulation, final War3ID lightningId,
			final CUnit source, final CUnit target, final Float duration) {
		attachSimulation(simulation);
		this.emitter.emit(Type.LIGHTNING_CREATED, handle(source), handle(target), lightningId, source.getX(),
				source.getY(), source.getFlyHeight(), 0, duration == null ? 0 : duration, "lightning");
		return removableLightning(source, target, lightningId);
	}

	@Override
	public SimulationRenderComponentLightning createAbilityLightning(final CSimulation simulation,
			final War3ID lightningId, final CUnit source, final CUnit target, final int index) {
		return createAbilityLightning(simulation, lightningId, source, target, index, null);
	}

	@Override
	public SimulationRenderComponentLightning createAbilityLightning(final CSimulation simulation,
			final War3ID lightningId, final CUnit source, final CUnit target, final int index, final Float duration) {
		attachSimulation(simulation);
		this.emitter.emit(Type.LIGHTNING_CREATED, handle(source), handle(target), lightningId, source.getX(),
				source.getY(), source.getFlyHeight(), 0, duration == null ? 0 : duration,
				"ability-lightning;index=" + index);
		return removableLightning(source, target, lightningId);
	}

	@Override
	public CUnit createUnit(final CSimulation simulation, final War3ID typeId, final int playerIndex, final float x,
			final float y, final float facing) {
		attachSimulation(simulation);
		final CUnit unit = simulation.internalCreateUnit(typeId, playerIndex, x, y, facing,
				getBuildingPathingPixelMap(typeId));
		if (unit != null) {
			unit.setUnitAnimationListener(new HeadlessUnitAnimationListener(unit, this.emitter));
			this.emitter.emit(Type.UNIT_CREATED, unit.getHandleId(), 0, typeId, x, y, unit.getFlyHeight(), 0, 0,
					"player=" + playerIndex + ";facing=" + facing);
		}
		return unit;
	}

	@Override
	public CItem createItem(final CSimulation simulation, final War3ID typeId, final float x, final float y) {
		attachSimulation(simulation);
		final CItem item = simulation.internalCreateItem(typeId, x, y);
		if (item != null) {
			this.emitter.emit(Type.ITEM_CREATED, item.getHandleId(), 0, typeId, x, y, 0, 0, 0, "created");
		}
		return item;
	}

	@Override
	public CDestructable createDestructable(final War3ID typeId, final float x, final float y, final float facing,
			final float scale, final int variation) {
		return createDestructableZ(typeId, x, y, this.terrainSampler.getGroundHeight(x, y), facing, scale, variation);
	}

	@Override
	public CDestructable createDestructableZ(final War3ID typeId, final float x, final float y, final float z,
			final float facing, final float scale, final int variation) {
		final CSimulation simulation = requireSimulation();
		final RgbaImage alivePathingImage = getDestructablePathingPixelMap(typeId);
		final RgbaImage deathPathingImage = getDestructablePathingDeathPixelMap(typeId);
		final RemovablePathingMapInstance alivePathing = alivePathingImage == null ? null
				: simulation.getPathingGrid().createRemovablePathingOverlayTexture(x, y, (int) facing, alivePathingImage);
		final RemovablePathingMapInstance deathPathing = deathPathingImage == null ? null
				: simulation.getPathingGrid().createRemovablePathingOverlayTexture(x, y, (int) facing, deathPathingImage);
		if (alivePathing != null) {
			alivePathing.add();
		}
		final CDestructable destructable = simulation.internalCreateDestructable(typeId, x, y, alivePathing,
				deathPathing);
		if (destructable != null) {
			this.emitter.emit(Type.DESTRUCTABLE_CREATED, destructable.getHandleId(), 0, typeId, x, y, z, 0, 0,
					"facing=" + facing + ";scale=" + scale + ";variation=" + variation);
		}
		return destructable;
	}

	@Override
	public void createInstantAttackEffect(final CSimulation simulation, final CUnit source,
			final CUnitAttackInstant attack, final CWidget target) {
		attachSimulation(simulation);
		this.emitter.emit(Type.EFFECT, handle(source), handle(target), source.getTypeId(), target.getX(), target.getY(),
				target.getFlyHeight() + target.getImpactZ(), 0, 0, "instant-attack;art=" + safe(attack.getProjectileArt()));
	}

	@Override
	public void spawnDamageSound(final CWidget damagedWidget, final String weaponSound, final String armorType) {
		emitWidget(Type.SOUND, damagedWidget, null,
				"damage;weapon=" + safe(weaponSound) + ";armor=" + safe(armorType));
	}

	@Override
	public void spawnUnitConstructionSound(final CUnit constructingUnit, final CUnit constructedStructure) {
		emitUnitSound(constructingUnit, "construction;target=" + handle(constructedStructure));
	}

	@Override
	public void removeUnit(final CUnit unit) {
		this.unitVertexColors.remove(unit);
		this.emitter.emit(Type.UNIT_REMOVED, handle(unit), 0, unit.getTypeId(), unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, "removed");
	}

	@Override
	public void removeDestructable(final CDestructable destructable) {
		this.emitter.emit(Type.DESTRUCTABLE_REMOVED, handle(destructable), 0, null, destructable.getX(),
				destructable.getY(), destructable.getFlyHeight(), 0, 0, "removed");
	}

	@Override
	public RgbaImage getBuildingPathingPixelMap(final War3ID rawcode) {
		return this.buildingPathingResolver.resolve(rawcode);
	}

	@Override
	public RgbaImage getDestructablePathingPixelMap(final War3ID rawcode) {
		return this.destructablePathingResolver.resolve(rawcode);
	}

	@Override
	public RgbaImage getDestructablePathingDeathPixelMap(final War3ID rawcode) {
		return this.destructableDeathPathingResolver.resolve(rawcode);
	}

	@Override
	public void spawnUnitConstructionFinishSound(final CUnit constructedStructure) {
		emitUnitSound(constructedStructure, "construction-finished");
	}

	@Override
	public void spawnUnitUpgradeFinishSound(final CUnit constructedStructure) {
		emitUnitSound(constructedStructure, "upgrade-finished");
	}

	@Override
	public void spawnDeathExplodeEffect(final CUnit unit, final War3ID explodesOnDeathBuffId) {
		emitUnitEffect(unit, explodesOnDeathBuffId, "death-explode");
	}

	@Override
	public void spawnGainLevelEffect(final CUnit unit) {
		emitUnitEffect(unit, unit.getTypeId(), "gain-level");
	}

	@Override
	public void spawnUnitReadySound(final CUnit trainedUnit) {
		emitUnitSound(trainedUnit, "unit-ready");
	}

	@Override
	public void unitRepositioned(final CUnit unit) {
		this.emitter.emit(Type.UNIT_REPOSITIONED, handle(unit), 0, unit.getTypeId(), unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, "instant");
	}

	@Override
	public TextTag spawnTextTag(final CUnit unit, final TextTagConfigType configType, final int displayAmount) {
		final String message;
		switch (configType) {
		case GOLD:
		case GOLD_BOUNTY:
		case LUMBER:
		case LUMBER_BOUNTY:
		case XP:
			message = "+" + displayAmount;
			break;
		case MISS_TEXT:
			message = "miss!";
			break;
		default:
			message = displayAmount + "!";
			break;
		}
		return spawnTextTag(unit, configType, message);
	}

	@Override
	public TextTag spawnTextTag(final CUnit unit, final TextTagConfigType configType, final String message) {
		final float x = unit == null ? 0 : unit.getX();
		final float y = unit == null ? 0 : unit.getY();
		final float z = this.terrainSampler.getGroundHeight(x, y) + (unit == null ? 0 : unit.getFlyHeight());
		final TextTag tag = new TextTag(new Vector3(x, y, z), new Vector2(0, 60f), message, Color.WHITE, 2f, 1f,
				DEFAULT_TEXT_TAG_HEIGHT, BUILTIN_TEXT_TAG_HANDLE_ID);
		this.textTags.add(tag);
		this.emitter.emit(Type.TEXT_TAG, handle(unit), 0, unit == null ? null : unit.getTypeId(), x, y, z, 0, 2f,
				"config=" + configType + ";text=" + safe(message));
		return tag;
	}

	@Override
	public TextTag createTextTag() {
		final TextTag tag = new TextTag(new Vector3(), new Vector2(), "", Color.WHITE, 100f, 0,
				DEFAULT_TEXT_TAG_HEIGHT, this.nextTextTagHandleId++);
		tag.setPermanent(true);
		this.textTags.add(tag);
		return tag;
	}

	@Override
	public void destroyTextTag(final TextTag textTag) {
		this.textTags.remove(textTag);
	}

	@Override
	public void spawnEffectOnUnit(final CUnit unit, final String effectPath) {
		emitUnitEffect(unit, null, "path=" + safe(effectPath));
	}

	@Override
	public void spawnTemporarySpellEffectOnUnit(final CUnit unit, final War3ID alias,
			final CEffectType effectType) {
		emitUnitEffect(unit, alias, "temporary;effect=" + effectType);
	}

	@Override
	public SimulationRenderComponentModel spawnPersistentSpellEffectOnUnit(final CUnit unit, final War3ID alias,
			final CEffectType effectType) {
		return persistentUnitEffect(unit, alias, effectType, 0);
	}

	@Override
	public SimulationRenderComponentModel spawnPersistentSpellEffectOnUnit(final CUnit unit, final War3ID alias,
			final CEffectType effectType, final int index) {
		return persistentUnitEffect(unit, alias, effectType, index);
	}

	@Override
	public SimulationRenderComponentModel spawnSpellEffectOnPoint(final float x, final float y, final float facing,
			final War3ID alias, final CEffectType effectType, final int index) {
		this.emitter.emit(Type.EFFECT, 0, 0, alias, x, y, this.terrainSampler.getGroundHeight(x, y), 0, 0,
				"persistent-point;effect=" + effectType + ";index=" + index + ";facing=" + facing);
		return removableModelEffect(0, alias, x, y);
	}

	@Override
	public void spawnTemporarySpellEffectOnPoint(final float x, final float y, final float facing, final War3ID alias,
			final CEffectType effectType, final int index) {
		this.emitter.emit(Type.EFFECT, 0, 0, alias, x, y, this.terrainSampler.getGroundHeight(x, y), 0, 0,
				"temporary-point;effect=" + effectType + ";index=" + index + ";facing=" + facing);
	}

	@Override
	public void spawnUIUnitGetItemSound(final CUnit unit, final CItem item) {
		emitUnitSound(unit, "item-get;item=" + handle(item));
	}

	@Override
	public void spawnUIUnitDropItemSound(final CUnit unit, final CItem item) {
		emitUnitSound(unit, "item-drop;item=" + handle(item));
	}

	@Override
	public SimulationRenderComponent spawnAbilitySoundEffect(final CUnit caster, final War3ID alias) {
		emitUnitSound(caster, "ability;alias=" + id(alias));
		return removableSound(caster, alias, "ability");
	}

	@Override
	public SimulationRenderComponent loopAbilitySoundEffect(final CUnit caster, final War3ID alias) {
		emitUnitSound(caster, "ability-loop;alias=" + id(alias));
		return removableSound(caster, alias, "ability-loop");
	}

	@Override
	public void stopAbilitySoundEffect(final CUnit caster, final War3ID alias) {
		this.emitter.emit(Type.SOUND_STOPPED, handle(caster), 0, alias, caster.getX(), caster.getY(),
				caster.getFlyHeight(), 0, 0, "ability");
	}

	@Override
	public void unitPreferredSelectionReplacement(final CUnit unit, final CUnit newUnit) {
		this.emitter.emit(Type.EFFECT, handle(unit), handle(newUnit), newUnit.getTypeId(), newUnit.getX(), newUnit.getY(),
				newUnit.getFlyHeight(), 0, 0, "selection-replacement");
	}

	@Override
	public void heroRevived(final CUnit unit) {
		this.emitter.emit(Type.HERO_REVIVED, handle(unit), 0, unit.getTypeId(), unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, "revived");
	}

	@Override
	public void heroDeathEvent(final CUnit unit) {
		this.emitter.emit(Type.HERO_DIED, handle(unit), 0, unit.getTypeId(), unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, "dissipate");
	}

	@Override
	public SimulationRenderComponentModel createSpellEffectOverDestructable(final CUnit source,
			final CDestructable target, final War3ID alias, final float artAttachmentHeight) {
		this.emitter.emit(Type.EFFECT, handle(source), handle(target), alias, target.getX(), target.getY(),
				target.getFlyHeight() + artAttachmentHeight, 0, 0, "persistent-destructable");
		return removableModelEffect(handle(source), alias, target.getX(), target.getY());
	}

	@Override
	public void unitUpgradingEvent(final CUnit unit, final War3ID upgradeIdType) {
		emitUnitEffect(unit, upgradeIdType, "upgrade-started");
	}

	@Override
	public void unitCancelUpgradingEvent(final CUnit unit, final War3ID upgradeIdType) {
		emitUnitEffect(unit, upgradeIdType, "upgrade-cancelled");
	}

	@Override
	public void setBlight(final float x, final float y, final float radius, final boolean blighted) {
		this.emitter.emit(Type.BLIGHT_CHANGED, 0, 0, null, x, y, 0, radius, 0, "blighted=" + blighted);
	}

	@Override
	public void unitUpdatedType(final CUnit unit, final War3ID typeId) {
		this.emitter.emit(Type.UNIT_TYPE_CHANGED, handle(unit), 0, typeId, unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, "type-changed");
	}

	@Override
	public void changeUnitColor(final CUnit unit, final int playerIndex) {
		emitColor(unit, "team=" + playerIndex);
	}

	@Override
	public void changeUnitPlayerColor(final CUnit unit, final int previousColor, final int newColor) {
		emitColor(unit, "player-color=" + previousColor + ':' + newColor);
	}

	@Override
	public void changeUnitVertexColor(final CUnit unit, final Color color) {
		changeUnitVertexColor(unit, color.r, color.g, color.b, color.a);
	}

	@Override
	public void changeUnitVertexColor(final CUnit unit, final float r, final float g, final float b) {
		changeUnitVertexColor(unit, r, g, b, getUnitVertexColor(unit)[3]);
	}

	@Override
	public void changeUnitVertexColor(final CUnit unit, final float r, final float g, final float b, final float a) {
		this.unitVertexColors.put(unit, new float[] { r, g, b, a });
		emitColor(unit, "vertex=" + r + ',' + g + ',' + b + ',' + a);
	}

	@Override
	public float[] getUnitVertexColor(final CUnit unit) {
		final float[] color = this.unitVertexColors.get(unit);
		return color == null ? new float[] { 1, 1, 1, 1 } : color.clone();
	}

	@Override
	public int getTerrainHeight(final float x, final float y) {
		return this.terrainSampler.getLayerHeight(x, y);
	}

	@Override
	public boolean isTerrainRomp(final float x, final float y) {
		return this.terrainSampler.isRomp(x, y);
	}

	@Override
	public boolean isTerrainWater(final float x, final float y) {
		return this.terrainSampler.isWater(x, y);
	}

	private static PathingImageResolver resolverOrEmpty(final PathingImageResolver resolver) {
		return resolver == null ? NO_PATHING_IMAGE : resolver;
	}

	private CSimulation requireSimulation() {
		if (this.simulation == null) {
			throw new IllegalStateException("attachSimulation must be called before creating destructables");
		}
		return this.simulation;
	}

	private float[] projectileLaunch(final CSimulation simulation, final CUnit source, final float launchX,
			final float launchY, final float launchFacing) {
		final War3ID typeId = source.getTypeId();
		final float offsetX = simulation.getUnitData().getProjectileLaunchX(typeId);
		final float offsetY = simulation.getUnitData().getProjectileLaunchY(typeId);
		final float offsetZ = simulation.getUnitData().getProjectileLaunchZ(typeId);
		final float sinFacing = (float) Math.sin(launchFacing);
		final float cosFacing = (float) Math.cos(launchFacing);
		final float x = launchX + (offsetY * cosFacing) + (offsetX * sinFacing);
		final float y = (launchY + (offsetY * sinFacing)) - (offsetX * cosFacing);
		final float z = this.terrainSampler.getGroundHeight(x, y) + source.getFlyHeight() + offsetZ;
		return new float[] { x, y, z };
	}

	private void emitProjectile(final CUnit source, final AbilityTarget target, final War3ID alias,
			final float[] launch, final float speed, final String detail) {
		this.emitter.emit(Type.PROJECTILE_CREATED, handle(source), handle(target), alias, launch[0], launch[1], launch[2],
				speed, 0, detail + ";target=" + target.getX() + ',' + target.getY());
	}

	private SimulationRenderComponentLightning removableLightning(final CUnit source, final CUnit target,
			final War3ID alias) {
		return new SimulationRenderComponentLightning() {
			private boolean removed;

			@Override
			public void remove() {
				if (!this.removed) {
					this.removed = true;
					HeadlessSimulationRenderController.this.emitter.emit(Type.LIGHTNING_REMOVED, handle(source),
							handle(target), alias, source.getX(), source.getY(), source.getFlyHeight(), 0, 0, "removed");
				}
			}

			@Override
			public void setColor(final float r, final float g, final float b, final float a) {
				HeadlessSimulationRenderController.this.emitter.emit(Type.EFFECT, handle(source), handle(target), alias,
						source.getX(), source.getY(), source.getFlyHeight(), 0, 0,
						"lightning-color=" + r + ',' + g + ',' + b + ',' + a);
			}

			@Override
			public boolean isRemoved() {
				return this.removed;
			}
		};
	}

	private SimulationRenderComponentModel persistentUnitEffect(final CUnit unit, final War3ID alias,
			final CEffectType effectType, final int index) {
		emitUnitEffect(unit, alias, "persistent;effect=" + effectType + ";index=" + index);
		return removableModelEffect(handle(unit), alias, unit.getX(), unit.getY());
	}

	private SimulationRenderComponentModel removableModelEffect(final int sourceHandle, final War3ID alias,
			final float x, final float y) {
		return new SimulationRenderComponentModel() {
			private float height;

			@Override
			public void remove() {
				HeadlessSimulationRenderController.this.emitter.emit(Type.EFFECT_REMOVED, sourceHandle, 0, alias, x, y,
						this.height, 0, 0, "removed");
			}

			@Override
			public void setHeight(final float height) {
				this.height = height;
			}
		};
	}

	private SimulationRenderComponent removableSound(final CUnit caster, final War3ID alias, final String detail) {
		return () -> this.emitter.emit(Type.SOUND_STOPPED, handle(caster), 0, alias, caster.getX(), caster.getY(),
				caster.getFlyHeight(), 0, 0, detail);
	}

	private void emitUnitSound(final CUnit unit, final String detail) {
		this.emitter.emit(Type.SOUND, handle(unit), 0, unit == null ? null : unit.getTypeId(),
				unit == null ? 0 : unit.getX(), unit == null ? 0 : unit.getY(), unit == null ? 0 : unit.getFlyHeight(), 0,
				0, detail);
	}

	private void emitUnitEffect(final CUnit unit, final War3ID alias, final String detail) {
		this.emitter.emit(Type.EFFECT, handle(unit), 0, alias, unit == null ? 0 : unit.getX(),
				unit == null ? 0 : unit.getY(), unit == null ? 0 : unit.getFlyHeight(), 0, 0, detail);
	}

	private void emitWidget(final Type type, final CWidget widget, final War3ID alias, final String detail) {
		this.emitter.emit(type, handle(widget), 0, alias, widget == null ? 0 : widget.getX(),
				widget == null ? 0 : widget.getY(), widget == null ? 0 : widget.getFlyHeight(), 0, 0, detail);
	}

	private void emitColor(final CUnit unit, final String detail) {
		this.emitter.emit(Type.UNIT_COLOR_CHANGED, handle(unit), 0, unit.getTypeId(), unit.getX(), unit.getY(),
				unit.getFlyHeight(), 0, 0, detail);
	}

	private static int handle(final AbilityTarget target) {
		return target instanceof CWidget ? ((CWidget) target).getHandleId() : 0;
	}

	private static String id(final War3ID alias) {
		return alias == null ? "" : alias.asStringValue();
	}

	private static String safe(final String value) {
		return value == null ? "" : value.replace(';', '_').replace('\n', ' ');
	}
}
