package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import com.etheller.warsmash.util.War3ID;

/** Immutable render/audio event emitted by a headless authoritative simulation. */
public final class HeadlessSimulationEvent {
	public enum Type {
		UNIT_CREATED,
		UNIT_REMOVED,
		UNIT_REPOSITIONED,
		ITEM_CREATED,
		DESTRUCTABLE_CREATED,
		DESTRUCTABLE_REMOVED,
		PROJECTILE_CREATED,
		ANIMATION,
		ANIMATION_QUEUED,
		EFFECT,
		EFFECT_REMOVED,
		LIGHTNING_CREATED,
		LIGHTNING_REMOVED,
		SOUND,
		SOUND_STOPPED,
		TEXT_TAG,
		HERO_REVIVED,
		HERO_DIED,
		UNIT_TYPE_CHANGED,
		UNIT_COLOR_CHANGED,
		BLIGHT_CHANGED,
		COMMAND_ERROR,
		UPGRADE_COMPLETE
	}

	private final long sequenceId;
	private final int gameTurnTick;
	private final Type type;
	private final int sourceHandleId;
	private final int targetHandleId;
	private final War3ID alias;
	private final float x;
	private final float y;
	private final float z;
	private final float speed;
	private final float duration;
	private final String detail;

	public HeadlessSimulationEvent(final long sequenceId, final int gameTurnTick, final Type type,
			final int sourceHandleId, final int targetHandleId, final War3ID alias, final float x, final float y,
			final float z, final float speed, final float duration, final String detail) {
		this.sequenceId = sequenceId;
		this.gameTurnTick = gameTurnTick;
		this.type = type;
		this.sourceHandleId = sourceHandleId;
		this.targetHandleId = targetHandleId;
		this.alias = alias;
		this.x = x;
		this.y = y;
		this.z = z;
		this.speed = speed;
		this.duration = duration;
		this.detail = detail;
	}

	public long getSequenceId() {
		return this.sequenceId;
	}

	public int getGameTurnTick() {
		return this.gameTurnTick;
	}

	public Type getType() {
		return this.type;
	}

	public int getSourceHandleId() {
		return this.sourceHandleId;
	}

	public int getTargetHandleId() {
		return this.targetHandleId;
	}

	public War3ID getAlias() {
		return this.alias;
	}

	public float getX() {
		return this.x;
	}

	public float getY() {
		return this.y;
	}

	public float getZ() {
		return this.z;
	}

	public float getSpeed() {
		return this.speed;
	}

	public float getDuration() {
		return this.duration;
	}

	public String getDetail() {
		return this.detail;
	}
}
