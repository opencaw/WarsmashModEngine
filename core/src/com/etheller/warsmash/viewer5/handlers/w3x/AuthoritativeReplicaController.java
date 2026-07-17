package com.etheller.warsmash.viewer5.handlers.w3x;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.etheller.warsmash.parsers.wewar.WeWarMapData;
import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.AnimationTokens.PrimaryTag;
import com.etheller.warsmash.viewer5.handlers.w3x.AnimationTokens.SecondaryTag;
import com.etheller.warsmash.viewer5.handlers.w3x.rendersim.RenderUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CItem;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit.QueueItemType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbilityDisableType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.autocast.CAutocastAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.generic.CLevelingAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.hero.CAbilityHero;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.inventory.CAbilityInventory;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityPointTarget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityTarget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.types.CAbilityType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.CDefenseType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttack;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.projectile.CProjectile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CPlayer;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.trigger.enumtypes.CEffectType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.util.SimulationRenderComponentLightning;
import com.etheller.warsmash.util.WarsmashConstants;

/**
 * Projects server snapshots into a paused Warsmash simulation used only for
 * rendering, selection and the native command card. No gameplay update runs
 * here: movement, combat, pathfinding, cooldowns and scripts remain owned by
 * the headless authority process.
 */
public final class AuthoritativeReplicaController {
	private final War3MapViewer viewer;
	private final CSimulation simulation;
	private final WeWarMapData mapData;
	private final Map<String, CUnit> entityToUnit = new LinkedHashMap<>();
	private final Map<String, CItem> entityToItem = new LinkedHashMap<>();
	private final Map<String, String> itemCarrierByEntity = new HashMap<>();
	private final Map<String, Integer> itemSlotByEntity = new HashMap<>();
	private final Map<String, CDestructable> entityToDestructable = new LinkedHashMap<>();
	private final Map<Integer, String> handleToEntity = new HashMap<>();
	private final Map<String, Map<String, Integer>> authorityAbilityByRawcode = new HashMap<>();
	private final Map<String, Map<Integer, Integer>> authorityAbilityByOrder = new HashMap<>();
	private final List<CProjectile> activeProjectiles = new ArrayList<>();
	private final Map<String, SimulationRenderComponentLightning> activeLightnings = new HashMap<>();
	private float projectileAccumulator;

	public AuthoritativeReplicaController(final War3MapViewer viewer) {
		this.viewer = viewer;
		this.simulation = viewer.simulation;
		if (!(viewer.mapMpq instanceof WeWarMapData)) {
			throw new IllegalStateException("Authoritative replica requires WeWarMapData");
		}
		this.mapData = (WeWarMapData) viewer.mapMpq;
		this.viewer.ensureDefaultDayNightModels(this.mapData.readEnvironment().getTileset());
		// Headless WeWar sessions bootstrap at noon. The render replica never runs
		// simulation turns, so without an explicit time its day/night models remain
		// pinned at hour zero and make the world effectively black.
		this.simulation.setGameTimeOfDayImmediate(12f);
		bindPlacedUnits();
		bindPlacedItems();
		bindPlacedDestructables();
	}

	private void bindPlacedUnits() {
		final List<String> ids = this.mapData.getUnitEntityIds();
		final List<CUnit> units = this.simulation.getUnits();
		final int count = Math.min(ids.size(), units.size());
		for (int index = 0; index < count; index++) {
			bind(ids.get(index), units.get(index));
		}
	}

	private void bind(final String entityId, final CUnit unit) {
		this.entityToUnit.put(entityId, unit);
		this.handleToEntity.put(unit.getHandleId(), entityId);
	}

	private void bindPlacedItems() {
		final List<String> ids = this.mapData.getItemEntityIds();
		final List<CItem> items = this.simulation.getItems();
		for (int index = 0; index < Math.min(ids.size(), items.size()); index++) {
			bind(ids.get(index), items.get(index));
		}
	}

	private void bindPlacedDestructables() {
		final List<String> ids = this.mapData.getDestructableEntityIds();
		final List<CDestructable> destructables = this.simulation.getDestructables();
		for (int index = 0; index < Math.min(ids.size(), destructables.size()); index++) {
			bind(ids.get(index), destructables.get(index));
		}
	}

	private void bind(final String entityId, final CItem item) {
		this.entityToItem.put(entityId, item);
		this.handleToEntity.put(item.getHandleId(), entityId);
	}

	private void bind(final String entityId, final CDestructable destructable) {
		this.entityToDestructable.put(entityId, destructable);
		this.handleToEntity.put(destructable.getHandleId(), entityId);
	}

	public String entityIdForHandle(final int handleId) {
		return this.handleToEntity.get(handleId);
	}

	public String authorityEventEntityId() {
		for (final Map.Entry<String, CUnit> entry : this.entityToUnit.entrySet()) {
			if (entry.getValue().getPlayerIndex() == this.viewer.getLocalPlayerIndex()) {
				return entry.getKey();
			}
		}
		return null;
	}

	public int authorityAbilityHandle(final int unitHandleId, final int localAbilityHandleId, final int orderId) {
		final String entityId = entityIdForHandle(unitHandleId);
		if (entityId == null) {
			return -1;
		}
		final CAbility localAbility = this.simulation.getAbility(localAbilityHandleId);
		if (localAbility != null) {
			final Map<String, Integer> byRawcode = this.authorityAbilityByRawcode.get(entityId);
			if (byRawcode != null) {
				Integer handle = byRawcode.get(idString(localAbility.getAlias()));
				if (handle == null) {
					handle = byRawcode.get(idString(localAbility.getCode()));
				}
				if (handle != null) {
					return handle;
				}
			}
		}
		final Map<Integer, Integer> byOrder = this.authorityAbilityByOrder.get(entityId);
		final Integer handle = byOrder == null ? null : byOrder.get(orderId);
		return handle == null ? -1 : handle;
	}

	public void applySnapshot(final String json) {
		final JsonValue root = new JsonReader().parse(json);
		if (!root.isObject() || !"snapshot".equals(root.getString("type", ""))) {
			throw new IllegalArgumentException("Expected authority snapshot");
		}
		if (root.has("gameTimeOfDay")) {
			this.simulation.setGameTimeOfDayImmediate(root.getFloat("gameTimeOfDay", 12f));
		}
		if (root.getBoolean("full", false)) {
			for (final CUnit unit : this.simulation.getUnits()) {
				unit.setHidden(true);
			}
		}
		final JsonValue removed = root.get("removedEntityIds");
		if (removed != null) {
			for (final JsonValue id : removed) {
				final CUnit unit = this.entityToUnit.get(id.asString());
				if (unit != null) {
					unit.setHidden(true);
				}
			}
		}
		final JsonValue entities = root.get("entities");
		if (entities != null) {
			for (final JsonValue entity : entities) {
				try {
					applyEntity(entity);
				}
				catch (final Throwable t) {
					throw new RuntimeException("applying entity " + safeString(entity, "id", "<unknown>"), t);
				}
			}
		}
		try {
			applyItems(root.get("items"), root.get("removedItemIds"));
		}
		catch (final Throwable t) {
			throw new RuntimeException("applying items", t);
		}
		try {
			applyDestructables(root.get("destructables"), root.get("removedDestructableIds"));
		}
		catch (final Throwable t) {
			throw new RuntimeException("applying destructables", t);
		}
		try {
			applyPlayers(root.get("players"));
		}
		catch (final Throwable t) {
			throw new RuntimeException("applying players", t);
		}
		final JsonValue events = root.get("events");
		if (events != null) {
			for (final JsonValue event : events) {
				try {
					applyEvent(event);
				}
				catch (final Throwable t) {
					throw new RuntimeException("applying event " + safeString(event, "type", "<unknown>"), t);
				}
			}
		}
		this.simulation.refreshFogOfWar();
		// The render replica deliberately does not advance CSimulation, so its fog GPU
		// timer never fires. Upload the freshly recomputed local-player visibility as
		// part of each authoritative snapshot instead of leaving the initial all-black
		// texture bound forever.
		this.viewer.terrain.reloadFogOfWarDataToGPU(this.simulation);
	}

	private void applyItems(final JsonValue states, final JsonValue removed) {
		if (removed != null) {
			for (final JsonValue id : removed) {
				final String entityId = id.asString();
				final CItem item = this.entityToItem.get(entityId);
				clearInventoryLink(entityId);
				if (item != null) item.setHidden(true);
			}
		}
		if (states == null || !states.isArray()) return;
		for (final JsonValue state : states) {
			final String id = state.getString("id", "");
			final String templateId = state.getString("templateId", "");
			if (id.isEmpty()) continue;
			CItem item = this.entityToItem.get(id);
			final String rawcode = this.mapData.resolveUnitRawcode(templateId);
			if (item == null && rawcode != null && rawcode.length() == 4) {
				item = this.simulation.createItem(War3ID.fromString(rawcode), state.getFloat("x", 0),
						state.getFloat("y", 0));
				if (item != null) bind(id, item);
			}
			if (item == null) continue;
			item.setX(state.getFloat("x", item.getX()), this.simulation.getWorldCollision());
			item.setY(state.getFloat("y", item.getY()), this.simulation.getWorldCollision());
			item.setCharges(state.getInt("charges", item.getCharges()));
			item.setLife(this.simulation, Math.max(0, state.getFloat("hp", item.getLife())));
			item.setHidden(hasTag(state.get("tags"), "hidden") || hasTag(state.get("tags"), "carried"));
			updateInventoryLink(id, item, optionalString(state, "carrierEntityId"),
					state.getInt("inventorySlot", -1));
		}
	}

	private void clearInventoryLink(final String itemEntityId) {
		final String carrierId = this.itemCarrierByEntity.remove(itemEntityId);
		final Integer slot = this.itemSlotByEntity.remove(itemEntityId);
		if (carrierId == null || slot == null) return;
		final CUnit carrier = this.entityToUnit.get(carrierId);
		final CAbilityInventory inventory = carrier == null ? null : carrier.getInventoryData();
		if (inventory != null) inventory.setReplicaItemInSlot(this.simulation, carrier, slot, null);
	}

	private void updateInventoryLink(final String itemEntityId, final CItem item, final String carrierId,
			final int slot) {
		final String previousCarrier = this.itemCarrierByEntity.get(itemEntityId);
		final Integer previousSlot = this.itemSlotByEntity.get(itemEntityId);
		if ((carrierId == null) || (slot < 0)) {
			clearInventoryLink(itemEntityId);
			return;
		}
		if (!carrierId.equals(previousCarrier) || previousSlot == null || previousSlot != slot) {
			clearInventoryLink(itemEntityId);
		}
		final CUnit carrier = this.entityToUnit.get(carrierId);
		final CAbilityInventory inventory = carrier == null ? null : carrier.getInventoryData();
		if (inventory == null || slot >= inventory.getItemCapacity()) return;
		inventory.setReplicaItemInSlot(this.simulation, carrier, slot, item);
		this.itemCarrierByEntity.put(itemEntityId, carrierId);
		this.itemSlotByEntity.put(itemEntityId, slot);
	}

	private void applyDestructables(final JsonValue states, final JsonValue removed) {
		if (states == null || !states.isArray()) return;
		for (final JsonValue state : states) {
			final String id = state.getString("id", "");
			final String templateId = state.getString("templateId", "");
			if (id.isEmpty()) continue;
			CDestructable destructable = this.entityToDestructable.get(id);
			final String rawcode = this.mapData.resolveUnitRawcode(templateId);
			if (destructable == null && rawcode != null && rawcode.length() == 4) {
				destructable = this.simulation.createDestructable(War3ID.fromString(rawcode),
						state.getFloat("x", 0), state.getFloat("y", 0), 0, 1, 0);
				if (destructable != null) bind(id, destructable);
			}
			if (destructable != null) {
				destructable.setLife(this.simulation, Math.max(0, state.getFloat("hp", destructable.getLife())));
			}
		}
		if (removed != null) {
			for (final JsonValue id : removed) {
				final CDestructable destructable = this.entityToDestructable.get(id.asString());
				if (destructable != null && destructable.isDead()) destructable.setLife(this.simulation, 0);
			}
		}
	}

	private void applyEntity(final JsonValue state) {
		if (!state.isObject()) {
			return;
		}
		final String entityId = state.getString("id", "");
		final String templateId = state.getString("templateId", "");
		if (entityId.isEmpty() || templateId.isEmpty()) {
			return;
		}
		CUnit unit = this.entityToUnit.get(entityId);
		final String rawcode = this.mapData.resolveUnitRawcode(templateId);
		if ((unit == null) && (rawcode != null) && (rawcode.length() == 4)) {
			unit = this.simulation.createUnit(War3ID.fromString(rawcode), state.getInt("playerIndex", 0),
					state.getFloat("x", 0), state.getFloat("y", 0),
					(float) Math.toDegrees(state.getFloat("facing", 0)));
			this.simulation.flushPendingUnitChanges();
			if (unit != null) {
				bind(entityId, unit);
			}
		}
		if (unit == null) {
			return;
		}
		if ((rawcode != null) && (rawcode.length() == 4)
				&& !rawcode.equals(unit.getTypeId().asStringValue())) {
			unit.setTypeId(this.simulation, War3ID.fromString(rawcode));
		}
		final int playerIndex = state.getInt("playerIndex", unit.getPlayerIndex());
		if (playerIndex != unit.getPlayerIndex()) {
			unit.setPlayerIndex(this.simulation, playerIndex, true);
		}
		if (state.has("maxHp")) {
			unit.setMaximumLife(Math.max(1, Math.round(state.getFloat("maxHp"))));
		}
		if (state.has("maxMana")) {
			unit.setMaximumMana(Math.max(0, Math.round(state.getFloat("maxMana"))));
		}
		if (state.has("moveSpeed")) {
			unit.setSpeed(Math.max(0, Math.round(state.getFloat("moveSpeed"))));
		}
		if (state.has("acquisitionRange")) {
			unit.setAcquisitionRange(Math.max(0, state.getFloat("acquisitionRange")));
		}
		if (state.has("defense")) {
			CDefenseType defenseType = unit.getDefenseType();
			try {
				defenseType = CDefenseType.valueOf(state.getString("defenseType", defenseType.name()));
			}
			catch (final IllegalArgumentException ignored) {
			}
			unit.setReplicaDefense(state.getFloat("defense", unit.getDefense()), defenseType);
		}
		unit.setPoint(state.getFloat("x", unit.getX()), state.getFloat("y", unit.getY()),
				this.simulation.getWorldCollision(), this.simulation.getRegionManager());
		unit.setFacing((float) Math.toDegrees(state.getFloat("facing", (float) Math.toRadians(unit.getFacing()))));
		unit.setLife(this.simulation, Math.max(0, state.getFloat("hp", unit.getLife())));
		if (state.has("mana")) {
			unit.setMana(Math.max(0, state.getFloat("mana", unit.getMana())));
		}
		unit.setHidden(hasTag(state.get("tags"), "hidden"));
		unit.setReplicaCorpseState(hasTag(state.get("tags"), "corpse"),
				hasTag(state.get("tags"), "bone-corpse"));
		final boolean constructing = state.getBoolean("constructing", false);
		if (unit.isConstructingOrUpgrading() != constructing) {
			unit.setConstructing(constructing);
		}
		unit.setConstructingPaused(state.getBoolean("constructingPaused", false));
		unit.setConstructionProgress(Math.max(0, state.getFloat("constructionProgress", 0)));
		applyBuildQueue(unit, state.get("buildQueue"), state.get("buildQueueTypes"));
		applyAbilities(entityId, unit, state.get("abilities"));
		applyAttacks(unit, state.get("attacks"));
		applyHeroState(unit, state.get("heroState"));
	}

	private void applyBuildQueue(final CUnit unit, final JsonValue rawcodes, final JsonValue types) {
		for (int index = 0; index < unit.getBuildQueue().length; index++) {
			final JsonValue rawcodeValue = rawcodes == null ? null : rawcodes.get(index);
			final JsonValue typeValue = types == null ? null : types.get(index);
			War3ID rawcode = null;
			QueueItemType queueType = null;
			if ((rawcodeValue != null) && !rawcodeValue.isNull() && (rawcodeValue.asString().length() == 4)) {
				rawcode = War3ID.fromString(rawcodeValue.asString());
			}
			if ((typeValue != null) && !typeValue.isNull()) {
				try {
					queueType = QueueItemType.valueOf(typeValue.asString());
				}
				catch (final IllegalArgumentException ignored) {
				}
			}
			unit.setReplicaBuildQueueItem(index, rawcode, queueType);
		}
	}

	private void applyAttacks(final CUnit unit, final JsonValue states) {
		if (states == null || !states.isArray()) return;
		final List<CUnitAttack> attacks = unit.getCurrentAttacks();
		int index = 0;
		for (final JsonValue state : states) {
			if (index >= attacks.size()) break;
			final CUnitAttack attack = attacks.get(index++);
			attack.setReplicaCombatState(state.getInt("minimumDamage", attack.getMinDamageDisplay()),
					state.getInt("maximumDamage", attack.getMaxDamageDisplay()),
					Math.max(0, Math.round(state.getFloat("range", attack.getRange()))),
					Math.max(0, state.getFloat("cooldown", attack.getCooldownTime())),
					Math.max(0, state.getFloat("animationDamagePoint", attack.getAnimationDamagePoint())),
					Math.max(0, state.getFloat("animationBackswingPoint", attack.getAnimationBackswingPoint())));
		}
		unit.notifyAttacksChanged();
	}

	private void applyHeroState(final CUnit unit, final JsonValue state) {
		if (state == null || !state.isObject()) return;
		boolean changed = false;
		for (final CAbility ability : unit.getAbilities()) {
			if (!(ability instanceof CAbilityHero)) {
				continue;
			}
			final CAbilityHero hero = (CAbilityHero) ability;
			final int skillPoints = state.getInt("skillPoints", hero.getSkillPoints());
			hero.setReplicaState(state.getInt("level", hero.getHeroLevel()),
					state.getInt("experience", hero.getXp()), skillPoints,
					state.getInt("strength", hero.getStrength().getCurrent()),
					state.getInt("agility", hero.getAgility().getCurrent()),
					state.getInt("intelligence", hero.getIntelligence().getCurrent()),
					state.getString("properName", hero.getProperName()),
					state.getBoolean("awaitingRevive", hero.isAwaitingRevive()),
					state.getBoolean("reviving", hero.isReviving()));
			changed = true;
		}
		if (changed) {
			unit.internalPublishHeroStatsChanged();
		}
	}

	private void applyAbilities(final String entityId, final CUnit unit, final JsonValue states) {
		if (states == null || !states.isArray()) {
			return;
		}
		final Map<String, Integer> byRawcode = new HashMap<>();
		final Map<Integer, Integer> byOrder = new HashMap<>();
		for (final JsonValue state : states) {
			final int authorityHandle = state.getInt("handleId", -1);
			final String code = state.getString("code", "");
			final String alias = state.getString("alias", "");
			if (authorityHandle < 0) {
				continue;
			}
			if (!code.isEmpty()) byRawcode.put(code, authorityHandle);
			if (!alias.isEmpty()) byRawcode.put(alias, authorityHandle);
			final JsonValue commands = state.get("commands");
			if (commands != null) {
				for (final JsonValue command : commands) {
					byOrder.put(command.getInt("orderId", 0), authorityHandle);
				}
			}
			CAbility local = findAbility(unit, code, alias);
			if (local == null && !state.getBoolean("itemAbility", false)) {
				final String abilityRawcode = alias.length() == 4 ? alias : code;
				if (abilityRawcode.length() == 4) {
					final CAbilityType<?> abilityType = this.simulation.getAbilityData()
							.getAbilityType(War3ID.fromString(abilityRawcode));
					if (abilityType != null) {
						local = abilityType.createAbility(this.simulation.getHandleIdAllocator().createId());
						unit.add(this.simulation, local);
					}
				}
			}
			if (local != null) {
				if (local instanceof CLevelingAbility) {
					final int level = state.getInt("level", ((CLevelingAbility) local).getLevel());
					if ((level > 0) && (((CLevelingAbility) local).getLevel() != level)) {
						((CLevelingAbility) local).setLevel(this.simulation, unit, level);
					}
				}
				if (local instanceof CAutocastAbility) {
					((CAutocastAbility) local).setAutoCastOn(unit, state.getBoolean("autocastActive", false));
				}
				local.setDisabled(state.getBoolean("disabled", false), CAbilityDisableType.TRIGGER);
				local.setIconShowing(state.getBoolean("iconShowing", true));
				final String cooldownRawcode = code.length() == 4 ? code : alias;
				if (cooldownRawcode.length() == 4) {
					unit.setReplicaCooldown(this.simulation, War3ID.fromString(cooldownRawcode),
							state.getFloat("cooldownRemaining", 0), state.getFloat("cooldownTotal", 0));
				}
			}
		}
		this.authorityAbilityByRawcode.put(entityId, byRawcode);
		this.authorityAbilityByOrder.put(entityId, byOrder);
	}

	private CAbility findAbility(final CUnit unit, final String code, final String alias) {
		for (final CAbility ability : unit.getAbilities()) {
			if (code.equals(idString(ability.getCode())) || alias.equals(idString(ability.getAlias()))) {
				return ability;
			}
		}
		return null;
	}

	private void applyPlayers(final JsonValue players) {
		if (players == null || !players.isArray()) {
			return;
		}
		for (final JsonValue state : players) {
			final int index = state.getInt("playerIndex", -1);
			if ((index < 0) || (index >= this.simulation.getPlayers().size())) {
				continue;
			}
			final CPlayer player = this.simulation.getPlayer(index);
			player.setGold(state.getInt("gold", player.getGold()));
			player.setLumber(state.getInt("lumber", player.getLumber()));
			player.setFoodUsed(state.getInt("foodUsed", player.getFoodUsed()));
			player.setFoodCap(state.getInt("foodCap", player.getFoodCap()));
		}
	}

	private void applyEvent(final JsonValue event) {
		final String type = event.getString("type", "");
		final String sourceId = optionalString(event, "sourceEntityId");
		final String targetId = optionalString(event, "targetEntityId");
		final CUnit source = sourceId == null ? null : this.entityToUnit.get(sourceId);
		final CUnit target = targetId == null ? null : this.entityToUnit.get(targetId);
		final String detail = event.getString("detail", "");
		final String aliasText = optionalString(event, "alias");
		final War3ID alias = aliasText != null && aliasText.length() == 4 ? War3ID.fromString(aliasText) : null;
		switch (type) {
		case "ANIMATION":
			playAnimation(source, detail, event.getFloat("speed", 1), event.getFloat("duration", 0), false);
			break;
		case "ANIMATION_QUEUED":
			playAnimation(source, detail, event.getFloat("speed", 1), event.getFloat("duration", 0), true);
			break;
		case "PROJECTILE_CREATED":
			spawnProjectile(source, target, alias, event, detail);
			break;
		case "LIGHTNING_CREATED":
			spawnLightning(sourceId, targetId, source, target, alias, event);
			break;
		case "LIGHTNING_REMOVED":
			removeLightning(sourceId, targetId, alias);
			break;
		case "EFFECT":
			this.viewer.spawnAuthoritativeEffect(source, alias, event.getFloat("x", 0), event.getFloat("y", 0), detail);
			break;
		case "SOUND":
			this.viewer.playAuthoritativeSound(source, alias, detail);
			break;
		case "TEXT_TAG":
			this.viewer.spawnAuthoritativeTextTag(source, event.getFloat("x", 0), event.getFloat("y", 0),
					event.getFloat("z", 0), detail);
			break;
		case "COMMAND_ERROR":
			this.viewer.getCommandErrorListener().showInterfaceError(this.viewer.getLocalPlayerIndex(), detail);
			break;
		case "UNIT_REPOSITIONED":
			if (source != null) {
				final RenderUnit render = this.viewer.getRenderPeer(source);
				if (render != null) render.repositioned(this.viewer);
			}
			break;
		case "UNIT_REMOVED":
			if (source != null) source.setHidden(true);
			break;
		case "BLIGHT_CHANGED":
			this.simulation.setBlight(event.getFloat("x", 0), event.getFloat("y", 0),
					event.getFloat("speed", 0), detail.contains("blighted=true"));
			break;
		default:
			break;
		}
	}

	private void playAnimation(final CUnit unit, final String detail, final float speed, final float duration,
			final boolean queued) {
		if (unit == null || unit.getUnitAnimationListener() == null) {
			return;
		}
		final Map<String, String> values = parseDetail(detail);
		final boolean force = Boolean.parseBoolean(values.get("force"));
		final String sequence = values.get("sequence");
		if (sequence != null) {
			try {
				unit.getUnitAnimationListener().playAnimation(force, Integer.parseInt(sequence), speed, true);
			}
			catch (final NumberFormatException ignored) {
			}
			return;
		}
		final String name = values.get("animation");
		if (name == null || "NONE".equals(name)) {
			return;
		}
		try {
			final PrimaryTag primary = PrimaryTag.valueOf(name);
			final EnumSet<SecondaryTag> tags = parseTags(values.get("tags"));
			if (queued) {
				unit.getUnitAnimationListener().queueAnimation(primary, tags, true);
			}
			else if (primary == PrimaryTag.WALK) {
				unit.getUnitAnimationListener().playWalkAnimation(force, speed, true);
			}
			else if (duration > 0) {
				unit.getUnitAnimationListener().playAnimationWithDuration(force, primary, tags, duration, true);
			}
			else {
				unit.getUnitAnimationListener().playAnimation(force, primary, tags, speed <= 0 ? 1 : speed, true);
			}
		}
		catch (final IllegalArgumentException ignored) {
		}
	}

	private void spawnProjectile(final CUnit source, final CUnit target, final War3ID alias, final JsonValue event,
			final String detail) {
		if (source == null) return;
		final Map<String, String> values = parseDetail(detail);
		AbilityTarget projectileTarget = target;
		if (projectileTarget == null) {
			final String targetPoint = values.get("target");
			if (targetPoint != null) {
				final String[] coordinates = targetPoint.split(",");
				if (coordinates.length == 2) {
					try {
						projectileTarget = new AbilityPointTarget(Float.parseFloat(coordinates[0]),
								Float.parseFloat(coordinates[1]));
					}
					catch (final NumberFormatException ignored) {
					}
				}
			}
		}
		if (projectileTarget == null) return;
		final CProjectile projectile = this.viewer.spawnAuthoritativeProjectile(source, projectileTarget, alias,
				values.get("art"), event.getFloat("x", source.getX()), event.getFloat("y", source.getY()),
				event.getFloat("z", 0), event.getFloat("speed", 900), parseFloat(values.get("arc"), 0),
				Boolean.parseBoolean(values.get("homing")));
		if (projectile != null) this.activeProjectiles.add(projectile);
	}

	private void spawnLightning(final String sourceId, final String targetId, final CUnit source, final CUnit target,
			final War3ID alias, final JsonValue event) {
		if (source == null || target == null || alias == null) return;
		final RenderUnit renderSource = this.viewer.getRenderPeer(source);
		final RenderUnit renderTarget = this.viewer.getRenderPeer(target);
		if (renderSource == null || renderTarget == null) return;
		final String key = lightningKey(sourceId, targetId, alias);
		final SimulationRenderComponentLightning prior = this.activeLightnings.remove(key);
		if (prior != null) prior.remove();
		final float duration = event.getFloat("duration", 0);
		this.activeLightnings.put(key,
				this.viewer.createLightning(alias, renderSource, renderTarget, duration > 0 ? duration : null));
	}

	private void removeLightning(final String sourceId, final String targetId, final War3ID alias) {
		if (alias == null) return;
		final SimulationRenderComponentLightning lightning = this.activeLightnings
				.remove(lightningKey(sourceId, targetId, alias));
		if (lightning != null) lightning.remove();
	}

	private static String lightningKey(final String sourceId, final String targetId, final War3ID alias) {
		return String.valueOf(sourceId) + '|' + String.valueOf(targetId) + '|' + alias.asStringValue();
	}

	public void update(final float deltaTime) {
		this.projectileAccumulator += Math.min(deltaTime, 0.25f);
		while (this.projectileAccumulator >= WarsmashConstants.SIMULATION_STEP_TIME) {
			this.projectileAccumulator -= WarsmashConstants.SIMULATION_STEP_TIME;
			final Iterator<CProjectile> iterator = this.activeProjectiles.iterator();
			while (iterator.hasNext()) {
				if (iterator.next().update(this.simulation)) iterator.remove();
			}
		}
	}

	private static boolean hasTag(final JsonValue tags, final String expected) {
		if (tags == null || !tags.isArray()) return false;
		for (final JsonValue tag : tags) if (expected.equals(tag.asString())) return true;
		return false;
	}

	private static Map<String, String> parseDetail(final String detail) {
		final Map<String, String> values = new HashMap<>();
		if (detail == null) return values;
		for (final String part : detail.split(";")) {
			final int equals = part.indexOf('=');
			if (equals > 0) values.put(part.substring(0, equals), part.substring(equals + 1));
		}
		return values;
	}

	private static EnumSet<SecondaryTag> parseTags(final String value) {
		final EnumSet<SecondaryTag> tags = EnumSet.noneOf(SecondaryTag.class);
		if (value == null) return tags;
		final String cleaned = value.replace("[", "").replace("]", "").trim();
		if (cleaned.isEmpty()) return tags;
		for (final String token : cleaned.split(",")) {
			try {
				tags.add(SecondaryTag.valueOf(token.trim()));
			}
			catch (final IllegalArgumentException ignored) {
			}
		}
		return tags;
	}

	private static float parseFloat(final String value, final float fallback) {
		try {
			return value == null ? fallback : Float.parseFloat(value);
		}
		catch (final NumberFormatException ignored) {
			return fallback;
		}
	}

	private static String optionalString(final JsonValue object, final String name) {
		if (object == null) return null;
		final JsonValue value = object.get(name);
		if ((value == null) || value.isNull()) return null;
		return value.asString();
	}

	private static String safeString(final JsonValue object, final String name, final String fallback) {
		final String value = optionalString(object, name);
		return value == null ? fallback : value;
	}

	private static String idString(final War3ID id) {
		return id == null ? "" : id.asStringValue();
	}
}
