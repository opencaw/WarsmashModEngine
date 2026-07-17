package com.etheller.warsmash.html.engineworker;

import org.teavm.jso.JSBody;

import com.etheller.warsmash.viewer5.handlers.w3x.AuthoritativeReplicaController;
import com.etheller.warsmash.viewer5.handlers.w3x.War3MapViewer;
import com.etheller.warsmash.viewer5.handlers.w3x.simulation.players.CPlayerUnitOrderListener;

/** Sends native Warcraft UI orders to the platform instead of mutating the browser simulation. */
public final class AuthoritativeReplicaOrderListener implements CPlayerUnitOrderListener {
	private final War3MapViewer viewer;

	public AuthoritativeReplicaOrderListener(final War3MapViewer viewer) {
		this.viewer = viewer;
	}

	@Override
	public void issueTargetOrder(final int unitHandleId, final int abilityHandleId, final int orderId,
			final int targetHandleId, final boolean queue) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		final String targetEntityId = replica.entityIdForHandle(targetHandleId);
		final int authorityAbility = replica.authorityAbilityHandle(unitHandleId, abilityHandleId, orderId);
		if (entityId == null || targetEntityId == null || authorityAbility < 0) return;
		postCommand("{\"kind\":\"target-order\",\"entityId\":" + quote(entityId)
				+ ",\"abilityHandleId\":" + authorityAbility + ",\"orderId\":" + orderId
				+ ",\"targetEntityId\":" + quote(targetEntityId) + ",\"queued\":" + queue + "}");
	}

	@Override
	public void issuePointOrder(final int unitHandleId, final int abilityHandleId, final int orderId,
			final float x, final float y, final boolean queue) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		final int authorityAbility = replica.authorityAbilityHandle(unitHandleId, abilityHandleId, orderId);
		if (entityId == null || authorityAbility < 0) return;
		postCommand("{\"kind\":\"point-order\",\"entityId\":" + quote(entityId)
				+ ",\"abilityHandleId\":" + authorityAbility + ",\"orderId\":" + orderId
				+ ",\"x\":" + x + ",\"y\":" + y + ",\"queued\":" + queue + "}");
	}

	@Override
	public void issueImmediateOrder(final int unitHandleId, final int abilityHandleId, final int orderId,
			final boolean queue) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		final int authorityAbility = replica.authorityAbilityHandle(unitHandleId, abilityHandleId, orderId);
		if (entityId == null || authorityAbility < 0) return;
		postCommand("{\"kind\":\"immediate-order\",\"entityId\":" + quote(entityId)
				+ ",\"abilityHandleId\":" + authorityAbility + ",\"orderId\":" + orderId
				+ ",\"queued\":" + queue + "}");
	}

	@Override
	public void issueDropItemAtPointOrder(final int unitHandleId, final int abilityHandleId, final int orderId,
			final int targetHandleId, final float x, final float y, final boolean queue) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		final String itemEntityId = replica.entityIdForHandle(targetHandleId);
		final int authorityAbility = replica.authorityAbilityHandle(unitHandleId, abilityHandleId, orderId);
		if (entityId == null || itemEntityId == null || authorityAbility < 0) return;
		postCommand("{\"kind\":\"drop-item-point\",\"entityId\":" + quote(entityId)
				+ ",\"abilityHandleId\":" + authorityAbility + ",\"orderId\":" + orderId
				+ ",\"itemEntityId\":" + quote(itemEntityId) + ",\"x\":" + x + ",\"y\":" + y
				+ ",\"queued\":" + queue + "}");
	}

	@Override
	public void issueDropItemAtTargetOrder(final int unitHandleId, final int abilityHandleId, final int orderId,
			final int targetItemHandleId, final int targetHeroHandleId, final boolean queue) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		final String itemEntityId = replica.entityIdForHandle(targetItemHandleId);
		final String targetEntityId = replica.entityIdForHandle(targetHeroHandleId);
		final int authorityAbility = replica.authorityAbilityHandle(unitHandleId, abilityHandleId, orderId);
		if (entityId == null || itemEntityId == null || targetEntityId == null || authorityAbility < 0) return;
		postCommand("{\"kind\":\"drop-item-target\",\"entityId\":" + quote(entityId)
				+ ",\"abilityHandleId\":" + authorityAbility + ",\"orderId\":" + orderId
				+ ",\"itemEntityId\":" + quote(itemEntityId) + ",\"targetEntityId\":"
				+ quote(targetEntityId) + ",\"queued\":" + queue + "}");
	}

	@Override
	public void unitCancelTrainingItem(final int unitHandleId, final int cancelIndex) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.entityIdForHandle(unitHandleId);
		if (entityId == null) return;
		postCommand("{\"kind\":\"cancel-training\",\"entityId\":" + quote(entityId)
				+ ",\"cancelIndex\":" + cancelIndex + "}");
	}

	@Override
	public void issueGuiPlayerEvent(final int eventId) {
		final AuthoritativeReplicaController replica = replica();
		if (replica == null) return;
		final String entityId = replica.authorityEventEntityId();
		if (entityId == null) return;
		postCommand("{\"kind\":\"gui-event\",\"entityId\":" + quote(entityId)
				+ ",\"eventId\":" + eventId + "}");
	}

	private AuthoritativeReplicaController replica() {
		return this.viewer.getAuthoritativeReplicaController();
	}

	private static String quote(final String value) {
		final StringBuilder result = new StringBuilder(value.length() + 2).append('"');
		for (int index = 0; index < value.length(); index++) {
			final char character = value.charAt(index);
			switch (character) {
			case '"': result.append("\\\""); break;
			case '\\': result.append("\\\\"); break;
			case '\n': result.append("\\n"); break;
			case '\r': result.append("\\r"); break;
			case '\t': result.append("\\t"); break;
			default: result.append(character); break;
			}
		}
		return result.append('"').toString();
	}

	@JSBody(params = { "json" }, script = "self.postMessage({kind:'wewar-order', command:JSON.parse(json)});")
	private static native void postCommand(String json);

}
