package com.etheller.warsmash.viewer5.handlers.w3x.simulation.headless;

@FunctionalInterface
public interface HeadlessSimulationEventListener {
	HeadlessSimulationEventListener DO_NOTHING = event -> {
	};

	void onEvent(HeadlessSimulationEvent event);
}
