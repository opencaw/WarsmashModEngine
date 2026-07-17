package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.util.WarsmashConstants;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CDestructable;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CItem;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbilityAttack;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.CAbilityMove;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.build.AbstractCAbilityBuild;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.combat.CAbilityColdArrows;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.generic.CLevelingAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.generic.GenericSingleIconActiveAbility;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.hero.CAbilityHero;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.item.shop.CAbilitySellItems;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.nightelf.root.CAbilityRoot;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.queue.CAbilityQueue;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.queue.CAbilityRally;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.upgrade.CAbilityUpgrade;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.behaviors.CBehavior;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.CTargetType;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttack;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.combat.attacks.CUnitAttackMissile;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.orders.OrderIds;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CPlayer;

/** Immutable state frame sent by an authoritative server to render clients. */
public final class HeadlessSimulationSnapshot {
	public static final class CommandState {
		private final int orderId;
		private final String action;
		private final String target;
		private final String dataId;

		private CommandState(final int orderId, final String action, final String target, final String dataId) {
			this.orderId = orderId;
			this.action = action;
			this.target = target;
			this.dataId = dataId;
		}

		public int getOrderId() { return this.orderId; }
		public String getAction() { return this.action; }
		public String getTarget() { return this.target; }
		public String getDataId() { return this.dataId; }
	}

	public static final class AbilityState {
		private final int handleId;
		private final String code;
		private final String alias;
		private final String category;
		private final int level;
		private final boolean disabled;
		private final boolean iconShowing;
		private final boolean physical;
		private final boolean universal;
		private final float cooldownRemaining;
		private final float cooldownTotal;
		private final int manaCost;
		private final int goldCost;
		private final int lumberCost;
		private final int foodCost;
		private final int usesRemaining;
		private final boolean autocastActive;
		private final boolean itemAbility;
		private final List<CommandState> commands;

		private AbilityState(final CSimulation simulation, final CUnit unit, final CAbility ability) {
			this.handleId = ability.getHandleId();
			this.code = ability.getCode().asStringValue();
			this.alias = ability.getAlias().asStringValue();
			this.category = ability.getAbilityCategory().name();
			this.level = ability instanceof CLevelingAbility ? ((CLevelingAbility) ability).getLevel() : 0;
			this.disabled = ability.isDisabled();
			this.iconShowing = ability.isIconShowing();
			this.physical = ability.isPhysical();
			this.universal = ability.isUniversal();
			this.itemAbility = ability.getItem() != null;
			this.cooldownRemaining = unit.getCooldownRemainingTicks(simulation, ability.getCode())
					* WarsmashConstants.SIMULATION_STEP_TIME;
			this.cooldownTotal = unit.getCooldownLengthDisplayTicks(simulation, ability.getCode())
					* WarsmashConstants.SIMULATION_STEP_TIME;
			if (ability instanceof GenericSingleIconActiveAbility) {
				final GenericSingleIconActiveAbility active = (GenericSingleIconActiveAbility) ability;
				this.manaCost = active.getUIManaCost();
				this.goldCost = active.getUIGoldCost();
				this.lumberCost = active.getUILumberCost();
				this.foodCost = active.getUIFoodCost();
				this.usesRemaining = active.getUsesRemaining();
				this.autocastActive = active.isAutoCastOn();
			}
			else {
				this.manaCost = 0;
				this.goldCost = 0;
				this.lumberCost = 0;
				this.foodCost = 0;
				this.usesRemaining = -1;
				this.autocastActive = false;
			}
			final List<CommandState> commandStates = new ArrayList<>();
			populateCommands(ability, commandStates);
			this.commands = Collections.unmodifiableList(commandStates);
		}

		private static void populateCommands(final CAbility ability, final List<CommandState> commands) {
			if (ability instanceof CAbilityMove) {
				commands.add(new CommandState(OrderIds.move, "MOVE", "POINT", null));
				commands.add(new CommandState(OrderIds.stop, "STOP", "NONE", null));
				commands.add(new CommandState(OrderIds.holdposition, "HOLD_POSITION", "NONE", null));
				commands.add(new CommandState(OrderIds.patrol, "PATROL", "POINT", null));
			}
			else if (ability instanceof CAbilityAttack) {
				commands.add(new CommandState(OrderIds.attack, "ATTACK", "POINT_OR_UNIT", null));
			}
			else if (ability instanceof AbstractCAbilityBuild) {
				addRawcodeCommands(commands, ((AbstractCAbilityBuild) ability).getStructuresBuilt(), "BUILD", "POINT");
			}
			else if (ability instanceof CAbilityQueue) {
				final CAbilityQueue queue = (CAbilityQueue) ability;
				addRawcodeCommands(commands, queue.getUnitsTrained(), "TRAIN", "NONE");
				addRawcodeCommands(commands, queue.getResearchesAvailable(), "RESEARCH", "NONE");
			}
			else if (ability instanceof CAbilityUpgrade) {
				addRawcodeCommands(commands, ((CAbilityUpgrade) ability).getUpgradesTo(), "UPGRADE", "NONE");
			}
			else if (ability instanceof CAbilitySellItems) {
				addRawcodeCommands(commands, ((CAbilitySellItems) ability).getItemsSold(), "SELL_ITEM", "NONE");
			}
			else if (ability instanceof CAbilityHero) {
				addRawcodeCommands(commands, ((CAbilityHero) ability).getSkillsAvailable(), "LEARN_SKILL", "NONE");
			}
			else if (ability instanceof CAbilityRally) {
				commands.add(new CommandState(((CAbilityRally) ability).getBaseOrderId(), "RALLY", "POINT_OR_UNIT", null));
			}
			else if (ability instanceof CAbilityRoot) {
				commands.add(new CommandState(((CAbilityRoot) ability).getBaseOrderId(), "ROOT", "AUTO", null));
			}
			else if (ability instanceof CAbilityColdArrows) {
				commands.add(new CommandState(OrderIds.coldarrowstarg, "ABILITY", "UNIT", ability.getAlias().asStringValue()));
				commands.add(new CommandState(OrderIds.coldarrows, "AUTOCAST_ON", "NONE", ability.getAlias().asStringValue()));
				commands.add(new CommandState(OrderIds.uncoldarrows, "AUTOCAST_OFF", "NONE", ability.getAlias().asStringValue()));
			}
			else if (ability instanceof GenericSingleIconActiveAbility) {
				final GenericSingleIconActiveAbility active = (GenericSingleIconActiveAbility) ability;
				commands.add(new CommandState(active.getBaseOrderId(), "ABILITY", "AUTO", ability.getAlias().asStringValue()));
				if (active.getAutoCastOnOrderId() != 0) {
					commands.add(new CommandState(active.getAutoCastOnOrderId(), "AUTOCAST_ON", "NONE", ability.getAlias().asStringValue()));
				}
				if (active.getAutoCastOffOrderId() != 0) {
					commands.add(new CommandState(active.getAutoCastOffOrderId(), "AUTOCAST_OFF", "NONE", ability.getAlias().asStringValue()));
				}
			}
			commands.sort(Comparator.comparingInt(CommandState::getOrderId).thenComparing(CommandState::getAction));
		}

		private static void addRawcodeCommands(final List<CommandState> commands,
				final Iterable<War3ID> rawcodes, final String action, final String target) {
			for (final War3ID rawcode : rawcodes) {
				commands.add(new CommandState(rawcode.getValue(), action, target, rawcode.asStringValue()));
			}
		}

		public int getHandleId() { return this.handleId; }
		public String getCode() { return this.code; }
		public String getAlias() { return this.alias; }
		public String getCategory() { return this.category; }
		public int getLevel() { return this.level; }
		public boolean isDisabled() { return this.disabled; }
		public boolean isIconShowing() { return this.iconShowing; }
		public boolean isPhysical() { return this.physical; }
		public boolean isUniversal() { return this.universal; }
		public float getCooldownRemaining() { return this.cooldownRemaining; }
		public float getCooldownTotal() { return this.cooldownTotal; }
		public int getManaCost() { return this.manaCost; }
		public int getGoldCost() { return this.goldCost; }
		public int getLumberCost() { return this.lumberCost; }
		public int getFoodCost() { return this.foodCost; }
		public int getUsesRemaining() { return this.usesRemaining; }
		public boolean isAutocastActive() { return this.autocastActive; }
		public boolean isItemAbility() { return this.itemAbility; }
		public List<CommandState> getCommands() { return this.commands; }
	}

	public static final class AttackState {
		private final int minimumDamage;
		private final int maximumDamage;
		private final int range;
		private final float cooldown;
		private final float animationDamagePoint;
		private final float animationBackswingPoint;
		private final String attackType;
		private final String weaponType;
		private final String weaponSound;
		private final List<String> targetsAllowed;
		private final String projectileArt;
		private final int projectileSpeed;
		private final float projectileArc;
		private final boolean projectileHoming;

		private AttackState(final CUnitAttack attack) {
			this.minimumDamage = attack.getMinDamageDisplay();
			this.maximumDamage = attack.getMaxDamageDisplay();
			this.range = attack.getRange();
			this.cooldown = attack.getCooldownTime();
			this.animationDamagePoint = attack.getAnimationDamagePoint();
			this.animationBackswingPoint = attack.getAnimationBackswingPoint();
			this.attackType = attack.getAttackType().name();
			this.weaponType = attack.getWeaponType().name();
			this.weaponSound = attack.getWeaponSound();
			final List<String> targetNames = new ArrayList<>();
			for (final CTargetType targetType : attack.getTargetsAllowed()) targetNames.add(targetType.name());
			Collections.sort(targetNames);
			this.targetsAllowed = Collections.unmodifiableList(targetNames);
			if (attack instanceof CUnitAttackMissile) {
				final CUnitAttackMissile missile = (CUnitAttackMissile) attack;
				this.projectileArt = missile.getProjectileArt();
				this.projectileSpeed = missile.getProjectileSpeed();
				this.projectileArc = missile.getProjectileArc();
				this.projectileHoming = missile.isProjectileHomingEnabled();
			}
			else {
				this.projectileArt = null;
				this.projectileSpeed = 0;
				this.projectileArc = 0;
				this.projectileHoming = false;
			}
		}

		public int getMinimumDamage() { return this.minimumDamage; }
		public int getMaximumDamage() { return this.maximumDamage; }
		public int getRange() { return this.range; }
		public float getCooldown() { return this.cooldown; }
		public float getAnimationDamagePoint() { return this.animationDamagePoint; }
		public float getAnimationBackswingPoint() { return this.animationBackswingPoint; }
		public String getAttackType() { return this.attackType; }
		public String getWeaponType() { return this.weaponType; }
		public String getWeaponSound() { return this.weaponSound; }
		public List<String> getTargetsAllowed() { return this.targetsAllowed; }
		public String getProjectileArt() { return this.projectileArt; }
		public int getProjectileSpeed() { return this.projectileSpeed; }
		public float getProjectileArc() { return this.projectileArc; }
		public boolean isProjectileHoming() { return this.projectileHoming; }
	}

	public static final class HeroState {
		private final int level;
		private final int experience;
		private final int skillPoints;
		private final int strength;
		private final int agility;
		private final int intelligence;
		private final String properName;
		private final boolean awaitingRevive;
		private final boolean reviving;

		private HeroState(final CAbilityHero hero) {
			this.level = hero.getHeroLevel();
			this.experience = hero.getXp();
			this.skillPoints = hero.getSkillPoints();
			this.strength = hero.getStrength().getCurrent();
			this.agility = hero.getAgility().getCurrent();
			this.intelligence = hero.getIntelligence().getCurrent();
			this.properName = hero.getProperName();
			this.awaitingRevive = hero.isAwaitingRevive();
			this.reviving = hero.isReviving();
		}

		public int getLevel() { return this.level; }
		public int getExperience() { return this.experience; }
		public int getSkillPoints() { return this.skillPoints; }
		public int getStrength() { return this.strength; }
		public int getAgility() { return this.agility; }
		public int getIntelligence() { return this.intelligence; }
		public String getProperName() { return this.properName; }
		public boolean isAwaitingRevive() { return this.awaitingRevive; }
		public boolean isReviving() { return this.reviving; }
	}

	public static final class UnitState {
		private final int handleId;
		private final String typeId;
		private final int playerIndex;
		private final float x;
		private final float y;
		private final float flyHeight;
		private final float facing;
		private final float life;
		private final float maximumLife;
		private final float mana;
		private final float maximumMana;
		private final int speed;
		private final float defense;
		private final String defenseType;
		private final float collisionSize;
		private final float acquisitionRange;
		private final int orderId;
		private final boolean dead;
		private final boolean corpse;
		private final boolean boneCorpse;
		private final boolean hero;
		private final boolean building;
		private final boolean hidden;
		private final boolean constructing;
		private final boolean constructingPaused;
		private final float constructionProgress;
		private final List<String> buildQueue;
		private final List<String> buildQueueTypes;
		private final List<AbilityState> abilities;
		private final List<AttackState> attacks;
		private final HeroState heroState;

		private UnitState(final CSimulation simulation, final CUnit unit) {
			this.handleId = unit.getHandleId();
			this.typeId = unit.getTypeId().asStringValue();
			this.playerIndex = unit.getPlayerIndex();
			this.x = unit.getX();
			this.y = unit.getY();
			this.flyHeight = unit.getFlyHeight();
			this.facing = unit.getFacing();
			this.life = unit.getLife();
			this.maximumLife = unit.getMaximumLife();
			this.mana = unit.getMana();
			this.maximumMana = unit.getMaximumMana();
			this.speed = unit.getSpeed();
			this.defense = unit.getDefense();
			this.defenseType = unit.getDefenseType().name();
			this.collisionSize = unit.getUnitType().getCollisionSize();
			this.acquisitionRange = unit.getAcquisitionRange();
			final CBehavior behavior = unit.getCurrentBehavior();
			this.orderId = behavior == null ? 0 : behavior.getHighlightOrderId();
			this.dead = unit.isDead();
			this.corpse = unit.isCorpse();
			this.boneCorpse = unit.isBoneCorpse();
			this.hero = unit.isHero();
			this.building = unit.isBuilding();
			this.hidden = unit.isHidden();
			this.constructing = unit.isConstructingOrUpgrading();
			this.constructingPaused = unit.isConstructingPaused();
			this.constructionProgress = unit.getConstructionProgress();
			final List<String> queueRawcodes = new ArrayList<>();
			final List<String> queueTypes = new ArrayList<>();
			for (int index = 0; index < unit.getBuildQueue().length; index++) {
				queueRawcodes.add(unit.getBuildQueue()[index] == null ? null
						: unit.getBuildQueue()[index].asStringValue());
				queueTypes.add(unit.getBuildQueueTypes()[index] == null ? null
						: unit.getBuildQueueTypes()[index].name());
			}
			this.buildQueue = Collections.unmodifiableList(queueRawcodes);
			this.buildQueueTypes = Collections.unmodifiableList(queueTypes);
			final List<AbilityState> abilityStates = new ArrayList<>();
			for (final CAbility ability : unit.getAbilities()) abilityStates.add(new AbilityState(simulation, unit, ability));
			abilityStates.sort(Comparator.comparingInt(AbilityState::getHandleId));
			this.abilities = Collections.unmodifiableList(abilityStates);
			final List<AttackState> attackStates = new ArrayList<>();
			for (final CUnitAttack attack : unit.getCurrentAttacks()) attackStates.add(new AttackState(attack));
			this.attacks = Collections.unmodifiableList(attackStates);
			this.heroState = unit.getHeroData() == null ? null : new HeroState(unit.getHeroData());
		}

		public int getHandleId() {
			return this.handleId;
		}

		public String getTypeId() {
			return this.typeId;
		}

		public int getPlayerIndex() {
			return this.playerIndex;
		}

		public float getX() {
			return this.x;
		}

		public float getY() {
			return this.y;
		}

		public float getFlyHeight() {
			return this.flyHeight;
		}

		public float getFacing() {
			return this.facing;
		}

		public float getLife() {
			return this.life;
		}

		public float getMaximumLife() {
			return this.maximumLife;
		}

		public float getMana() {
			return this.mana;
		}

		public float getMaximumMana() {
			return this.maximumMana;
		}

		public int getSpeed() {
			return this.speed;
		}

		public float getDefense() { return this.defense; }

		public String getDefenseType() { return this.defenseType; }

		public float getCollisionSize() { return this.collisionSize; }

		public float getAcquisitionRange() {
			return this.acquisitionRange;
		}

		public int getOrderId() {
			return this.orderId;
		}

		public boolean isDead() {
			return this.dead;
		}

		public boolean isCorpse() {
			return this.corpse;
		}

		public boolean isBoneCorpse() {
			return this.boneCorpse;
		}

		public boolean isHero() {
			return this.hero;
		}

		public boolean isBuilding() {
			return this.building;
		}

		public boolean isHidden() {
			return this.hidden;
		}

		public boolean isConstructing() { return this.constructing; }

		public boolean isConstructingPaused() { return this.constructingPaused; }

		public float getConstructionProgress() { return this.constructionProgress; }

		public List<String> getBuildQueue() { return this.buildQueue; }

		public List<String> getBuildQueueTypes() { return this.buildQueueTypes; }

		public List<AbilityState> getAbilities() { return this.abilities; }

		public List<AttackState> getAttacks() { return this.attacks; }

		public HeroState getHeroState() { return this.heroState; }
	}

	public static final class ItemState {
		private final int handleId;
		private final String typeId;
		private final float x;
		private final float y;
		private final float life;
		private final float maximumLife;
		private final int charges;
		private final boolean dead;
		private final boolean hidden;
		private final int carrierHandleId;
		private final int inventorySlot;

		private ItemState(final CItem item) {
			this.handleId = item.getHandleId();
			this.typeId = item.getTypeId().asStringValue();
			this.x = item.getX();
			this.y = item.getY();
			this.life = item.getLife();
			this.maximumLife = item.getMaxLife();
			this.charges = item.getCharges();
			this.dead = item.isDead();
			this.hidden = item.isHidden();
			this.carrierHandleId = item.getContainedUnit() == null ? 0 : item.getContainedUnit().getHandleId();
			this.inventorySlot = item.getContainedInventory() == null ? -1
					: item.getContainedInventory().getSlotForItem(item);
		}

		public int getHandleId() { return this.handleId; }
		public String getTypeId() { return this.typeId; }
		public float getX() { return this.x; }
		public float getY() { return this.y; }
		public float getLife() { return this.life; }
		public float getMaximumLife() { return this.maximumLife; }
		public int getCharges() { return this.charges; }
		public boolean isDead() { return this.dead; }
		public boolean isHidden() { return this.hidden; }
		public int getCarrierHandleId() { return this.carrierHandleId; }
		public int getInventorySlot() { return this.inventorySlot; }
	}

	public static final class PlayerState {
		private final int playerIndex;
		private final String name;
		private final int team;
		private final int color;
		private final String controller;
		private final int gold;
		private final int lumber;
		private final int foodUsed;
		private final int foodCap;
		private final int foodCapCeiling;

		private PlayerState(final CPlayer player) {
			this.playerIndex = player.getId();
			this.name = player.getName();
			this.team = player.getTeam();
			this.color = player.getColor();
			this.controller = String.valueOf(player.getController());
			this.gold = player.getGold();
			this.lumber = player.getLumber();
			this.foodUsed = player.getFoodUsed();
			this.foodCap = player.getFoodCap();
			this.foodCapCeiling = player.getFoodCapCeiling();
		}

		public int getPlayerIndex() { return this.playerIndex; }
		public String getName() { return this.name; }
		public int getTeam() { return this.team; }
		public int getColor() { return this.color; }
		public String getController() { return this.controller; }
		public int getGold() { return this.gold; }
		public int getLumber() { return this.lumber; }
		public int getFoodUsed() { return this.foodUsed; }
		public int getFoodCap() { return this.foodCap; }
		public int getFoodCapCeiling() { return this.foodCapCeiling; }
	}

	public static final class DestructableState {
		private final int handleId;
		private final float x;
		private final float y;
		private final float life;
		private final float maximumLife;
		private final boolean dead;

		private DestructableState(final CDestructable destructable) {
			this.handleId = destructable.getHandleId();
			this.x = destructable.getX();
			this.y = destructable.getY();
			this.life = destructable.getLife();
			this.maximumLife = destructable.getMaxLife();
			this.dead = destructable.isDead();
		}

		public int getHandleId() {
			return this.handleId;
		}

		public float getX() {
			return this.x;
		}

		public float getY() {
			return this.y;
		}

		public float getLife() {
			return this.life;
		}

		public float getMaximumLife() {
			return this.maximumLife;
		}

		public boolean isDead() {
			return this.dead;
		}
	}

	private final int gameTurnTick;
	private final float gameTimeOfDay;
	private final long stateHash;
	private final List<UnitState> units;
	private final List<ItemState> items;
	private final List<DestructableState> destructables;
	private final List<PlayerState> players;

	private HeadlessSimulationSnapshot(final CSimulation simulation) {
		this.gameTurnTick = simulation.getGameTurnTick();
		this.gameTimeOfDay = simulation.getGameTimeOfDay();
		this.stateHash = simulation.computeStateHash();
		final List<UnitState> unitStates = new ArrayList<>();
		for (final CUnit unit : simulation.getUnits()) {
			unitStates.add(new UnitState(simulation, unit));
		}
		unitStates.sort(Comparator.comparingInt(UnitState::getHandleId));
		this.units = Collections.unmodifiableList(unitStates);
		final List<ItemState> itemStates = new ArrayList<>();
		for (final CItem item : simulation.getItems()) {
			itemStates.add(new ItemState(item));
		}
		itemStates.sort(Comparator.comparingInt(ItemState::getHandleId));
		this.items = Collections.unmodifiableList(itemStates);
		final List<DestructableState> destructableStates = new ArrayList<>();
		for (final CDestructable destructable : simulation.getDestructables()) {
			destructableStates.add(new DestructableState(destructable));
		}
		destructableStates.sort(Comparator.comparingInt(DestructableState::getHandleId));
		this.destructables = Collections.unmodifiableList(destructableStates);
		final List<PlayerState> playerStates = new ArrayList<>();
		for (final CPlayer player : simulation.getPlayers()) {
			playerStates.add(new PlayerState(player));
		}
		playerStates.sort(Comparator.comparingInt(PlayerState::getPlayerIndex));
		this.players = Collections.unmodifiableList(playerStates);
	}

	public static HeadlessSimulationSnapshot capture(final CSimulation simulation) {
		return new HeadlessSimulationSnapshot(simulation);
	}

	public int getGameTurnTick() {
		return this.gameTurnTick;
	}

	public float getGameTimeOfDay() {
		return this.gameTimeOfDay;
	}

	public long getStateHash() {
		return this.stateHash;
	}

	public List<UnitState> getUnits() {
		return this.units;
	}

	public List<ItemState> getItems() {
		return this.items;
	}

	public List<DestructableState> getDestructables() {
		return this.destructables;
	}

	public List<PlayerState> getPlayers() {
		return this.players;
	}
}
