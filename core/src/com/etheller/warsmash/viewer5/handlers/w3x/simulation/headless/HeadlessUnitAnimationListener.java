package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import java.util.EnumSet;

import com.etheller.warsmash.viewer5.handlers.w3x.AnimationTokens.PrimaryTag;
import com.etheller.warsmash.viewer5.handlers.w3x.AnimationTokens.SecondaryTag;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnit;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CUnitAnimationListener;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.abilities.targeting.AbilityTarget;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent.Type;

final class HeadlessUnitAnimationListener implements CUnitAnimationListener {
	private final CUnit unit;
	private final HeadlessSimulationEventEmitter emitter;
	private final EnumSet<SecondaryTag> secondaryTags = EnumSet.noneOf(SecondaryTag.class);
	private PrimaryTag current = PrimaryTag.STAND;
	private float currentSpeed = 1f;
	private float currentDuration;
	private EnumSet<SecondaryTag> currentAnimationTags = EnumSet.noneOf(SecondaryTag.class);

	HeadlessUnitAnimationListener(final CUnit unit, final HeadlessSimulationEventEmitter emitter) {
		this.unit = unit;
		this.emitter = emitter;
	}

	@Override
	public void playAnimation(final boolean force, final PrimaryTag animationName,
			final EnumSet<SecondaryTag> secondaryAnimationTags, final float speedRatio,
			final boolean allowRarityVariations) {
		final PrimaryTag next = animationName == null ? PrimaryTag.STAND : animationName;
		final EnumSet<SecondaryTag> nextTags = copyTags(secondaryAnimationTags);
		if (!force && (this.current == next) && this.currentAnimationTags.equals(nextTags)
				&& nearlyEqual(this.currentSpeed, speedRatio) && (this.currentDuration == 0)) {
			return;
		}
		this.current = next;
		this.currentSpeed = speedRatio;
		this.currentDuration = 0;
		this.currentAnimationTags = nextTags;
		emit(Type.ANIMATION, animationDetail(animationName, secondaryAnimationTags, force, allowRarityVariations),
				speedRatio, 0);
	}

	@Override
	public void playAnimationWithDuration(final boolean force, final PrimaryTag animationName,
			final EnumSet<SecondaryTag> secondaryAnimationTags, final float duration,
			final boolean allowRarityVariations) {
		final PrimaryTag next = animationName == null ? PrimaryTag.STAND : animationName;
		final EnumSet<SecondaryTag> nextTags = copyTags(secondaryAnimationTags);
		if (!force && (this.current == next) && this.currentAnimationTags.equals(nextTags)
				&& nearlyEqual(this.currentDuration, duration)) {
			return;
		}
		this.current = next;
		this.currentSpeed = 1f;
		this.currentDuration = duration;
		this.currentAnimationTags = nextTags;
		emit(Type.ANIMATION, animationDetail(animationName, secondaryAnimationTags, force, allowRarityVariations), 1f,
				duration);
	}

	@Override
	public void playWalkAnimation(final boolean force, final float currentMovementSpeed,
			final boolean allowRarityVariations) {
		if (!force && (this.current == PrimaryTag.WALK) && this.currentAnimationTags.isEmpty()
				&& nearlyEqual(this.currentSpeed, currentMovementSpeed) && (this.currentDuration == 0)) {
			return;
		}
		this.current = PrimaryTag.WALK;
		this.currentSpeed = currentMovementSpeed;
		this.currentDuration = 0;
		this.currentAnimationTags = EnumSet.noneOf(SecondaryTag.class);
		emit(Type.ANIMATION, animationDetail(PrimaryTag.WALK, this.currentAnimationTags, force,
				allowRarityVariations), currentMovementSpeed, 0);
	}

	@Override
	public void playAnimation(final boolean force, final int sequenceIndex, final float speedRatio,
			final boolean allowRarityVariations) {
		this.currentSpeed = speedRatio;
		this.currentDuration = 0;
		emit(Type.ANIMATION, "sequence=" + sequenceIndex + ";force=" + force + ";rarity="
				+ allowRarityVariations, speedRatio, 0);
	}

	@Override
	public void queueAnimation(final PrimaryTag animationName, final EnumSet<SecondaryTag> secondaryAnimationTags,
			final boolean allowRarityVariations) {
		emit(Type.ANIMATION_QUEUED,
				animationDetail(animationName, secondaryAnimationTags, false, allowRarityVariations), 1f, 0);
	}

	@Override
	public boolean addSecondaryTag(final SecondaryTag secondaryTag) {
		return this.secondaryTags.add(secondaryTag);
	}

	@Override
	public boolean removeSecondaryTag(final SecondaryTag secondaryTag) {
		return this.secondaryTags.remove(secondaryTag);
	}

	@Override
	public void forceResetCurrentAnimation() {
		emit(Type.ANIMATION, animationDetail(this.current, this.currentAnimationTags, true, true), this.currentSpeed,
				this.currentDuration);
	}

	@Override
	public EnumSet<SecondaryTag> getSecondaryTags() {
		return EnumSet.copyOf(this.secondaryTags);
	}

	@Override
	public void lockTurretFacing(final AbilityTarget target) {
	}

	@Override
	public void clearTurretFacing() {
	}

	@Override
	public void lockHeadFacing(final AbilityTarget target) {
	}

	@Override
	public void clearHeadFacing() {
	}

	private EnumSet<SecondaryTag> copyTags(final EnumSet<SecondaryTag> tags) {
		return tags == null || tags.isEmpty() ? EnumSet.noneOf(SecondaryTag.class) : EnumSet.copyOf(tags);
	}

	private boolean nearlyEqual(final float left, final float right) {
		return Math.abs(left - right) < 0.0001f;
	}

	private String animationDetail(final PrimaryTag animationName, final EnumSet<SecondaryTag> animationTags,
			final boolean force, final boolean allowRarityVariations) {
		return "animation=" + (animationName == null ? "NONE" : animationName.name()) + ";tags="
				+ copyTags(animationTags) + ";secondary=" + this.secondaryTags + ";force=" + force + ";rarity="
				+ allowRarityVariations;
	}

	private void emit(final Type type, final String detail, final float speed, final float duration) {
		this.emitter.emit(type, this.unit.getHandleId(), 0, this.unit.getTypeId(), this.unit.getX(), this.unit.getY(),
				this.unit.getFlyHeight(), speed, duration, detail);
	}
}
