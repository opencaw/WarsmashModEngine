package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

import com.etheller.warsmash.util.War3ID;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.CSimulation;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless.HeadlessSimulationEvent.Type;

final class HeadlessSimulationEventEmitter {
	private final HeadlessSimulationEventListener listener;
	private CSimulation simulation;
	private long nextSequenceId;

	HeadlessSimulationEventEmitter(final HeadlessSimulationEventListener listener) {
		this.listener = listener == null ? HeadlessSimulationEventListener.DO_NOTHING : listener;
	}

	void attach(final CSimulation simulation) {
		if ((this.simulation != null) && (this.simulation != simulation)) {
			throw new IllegalStateException("Headless render controller cannot be shared by simulations");
		}
		this.simulation = simulation;
	}

	void emit(final Type type, final int sourceHandleId, final int targetHandleId, final War3ID alias, final float x,
			final float y, final float z, final float speed, final float duration, final String detail) {
		final int tick = this.simulation == null ? 0 : this.simulation.getGameTurnTick();
		this.listener.onEvent(new HeadlessSimulationEvent(this.nextSequenceId++, tick, type, sourceHandleId,
				targetHandleId, alias, x, y, z, speed, duration, detail));
	}
}
