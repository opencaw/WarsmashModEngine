package com.etheller.warsmash.html.engineworker;

import java.nio.charset.StandardCharsets;

import org.teavm.interop.Async;
import org.teavm.interop.AsyncCallback;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.IntIntMap;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Pixmap.Format;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.glutils.GLVersion;
import com.badlogic.gdx.graphics.glutils.ShapeRenderer;
import com.badlogic.gdx.graphics.glutils.ShapeRenderer.ShapeType;
import com.etheller.warsmash.datasources.CompoundDataSource;
import com.etheller.warsmash.datasources.DataSource;
import com.etheller.warsmash.datasources.InMemoryDataSource;
import com.etheller.warsmash.datasources.MpqDataSource;
import com.etheller.warsmash.html.worker.OpfsBridge;
import com.etheller.warsmash.html.worker.OpfsSeekableByteChannel;
import com.github.xpenatan.gdx.teavm.backends.web.WebGL30;
import com.github.xpenatan.gdx.teavm.backends.web.gl.WebGL2RenderingContextExt;

import mpq.MPQArchive;

/**
 * Phase 1 spike entrypoint for the engine-in-worker port.
 *
 * <p>Bootstraps the libGDX surface inside the worker:
 * <ul>
 *   <li>OffscreenCanvas → WebGL2 context → {@link WebGL30} (which extends
 *       {@code WebGL20}; both are DOM-free in gdx-teavm and reusable as-is).</li>
 *   <li>Wires {@link Gdx#gl}/{@code gl20}/{@code gl30}, {@link Gdx#graphics}
 *       ({@link WorkerGraphics}), {@link Gdx#app} ({@link WorkerApplication}).</li>
 *   <li>Constructs a {@link SpriteBatch} and a {@link ShapeRenderer} and
 *       renders coloured geometry every frame. The point of this layer of
 *       the spike is the surface-area diagnostic — TeaVM tells us which
 *       libGDX classes need workarounds before we can layer Texture/BitmapFont.</li>
 * </ul>
 */
public final class EngineWorkerMain {
	private static WorkerGraphics graphics;
	private static WorkerApplication app;
	private static WorkerInput input;
	private static SpriteBatch batch;
	private static ShapeRenderer shapes;
	private static Texture proceduralTexture;
	private static JSObject offscreenCanvasRef;
	private static InMemoryDataSource weWarMapSource;
	private static com.etheller.warsmash.WarsmashGdxMenuScreen realMenuScreen;
	private static String pendingWeWarMapJson;
	private static int pendingWeWarLocalPlayerIndex;
	private static String pendingWeWarRelayMapJson;
	private static int pendingWeWarRelayLocalPlayerIndex;
	private static String pendingWeWarRelaySessionToken;
	private static int pendingWeWarRelayServerSlot;
	private static String pendingWeWarRelayServerSlots;
	private static String pendingWeWarBrowserMapJson;
	private static boolean pendingWeWarBrowserHost;
	private static String pendingWeWarBrowserHostPeerId;
	private static String pendingWeWarBrowserSessionToken;
	private static int pendingWeWarBrowserServerSlot;
	private static String pendingWeWarBrowserServerSlots;
	private static String pendingWeWarBrowserSessionTokens;
	private static boolean authoritativeReplicaRequested;
	private static com.etheller.warsmash.viewer5.handlers.w3x.AuthoritativeReplicaController activeReplica;
	private static com.etheller.warsmash.viewer5.handlers.w3x.War3MapViewer pendingReplicaViewer;
	private static final int MAX_PENDING_AUTHORITY_SNAPSHOTS = 2;
	private static final java.util.List<String> pendingAuthoritySnapshots = new java.util.ArrayList<>();
	private static boolean pendingAuthorityHasFullSnapshot;

	private EngineWorkerMain() {
	}

	public static void main(final String[] args) {
		postMessage("engine-worker: java main running");
		// Block main() on the init message via @Async so subsequent setup
		// (especially OpfsBridge.openMpqHandle, which is itself @Async) runs
		// inside TeaVM's threading context. If we returned from main here and
		// did the work in a JS-callback context, async natives would trip
		// "Suspension point reached from non-threading context".
		final JSObject init = waitForInit("_");
		postMessage("engine-worker: init received, opening WebGL2");
		try {
			startRender(init);
		}
		catch (final Throwable t) {
			postMessage("engine-worker: STARTUP ERROR " + t);
			t.printStackTrace();
		}
	}

	private static void startRender(final JSObject init) {
		try {
			final JSObject offscreenCanvas = initCanvas(init);
			offscreenCanvasRef = offscreenCanvas;
			final JSObject ctx = getWebGL2Context(offscreenCanvas);
			if (ctx == null) {
				postMessage("engine-worker: ERROR webgl2 unavailable");
				return;
			}
			final WebGL2RenderingContextExt glContext = ctx.cast();
			final int backW = canvasWidth(offscreenCanvas);
			final int backH = canvasHeight(offscreenCanvas);
			final int cssW = initCssWidth(init);
			final int cssH = initCssHeight(init);

			// Wire libGDX globals. WebGL30 extends WebGL20 — installing it on
			// gl/gl20/gl30 enables the SpriteBatch VAO path. Wrapped via
			// HiDpiWebGL30 so logical-pixel viewport/scissor calls land in
			// back-buffer space without engine-code changes.
			final float dpiScale = (cssW > 0) ? (backW / (float) cssW) : 1f;
			final WebGL30 gl = new HiDpiWebGL30(glContext, dpiScale);
			Gdx.gl = gl;
			Gdx.gl20 = gl;
			Gdx.gl30 = gl;

			graphics = new WorkerGraphics(cssW, cssH, backW, backH);
			graphics.setGL20(gl);
			graphics.setGL30(gl);
			graphics.setGLVersion(new GLVersion(com.badlogic.gdx.Application.ApplicationType.WebGL,
					gl.glGetString(GL20.GL_VERSION),
					gl.glGetString(GL20.GL_VENDOR),
					gl.glGetString(GL20.GL_RENDERER)));
			Gdx.graphics = graphics;

			app = new WorkerApplication(graphics);
			Gdx.app = app;
			// Anchor WorkerApplication.getConfig in the reachable graph so
			// TeaVM keeps it on the prototype. The gdx-teavm emulated Pixmap
			// ctor does ((WebApplication)Gdx.app).getConfig() via dynamic
			// dispatch — without a real caller it'd be dead-code-eliminated.
			app.getConfig();

			input = new WorkerInput();
			input.initializePointer(cssW / 2, cssH / 2);
			Gdx.input = input;
			registerEventHandlers();

			Gdx.audio = new WorkerAudio();

			postMessage("engine-worker: Gdx wiring complete · logical " + cssW + "x" + cssH
					+ " · backbuffer " + backW + "x" + backH);

			batch = new SpriteBatch();
			postMessage("engine-worker: SpriteBatch constructed");

			shapes = new ShapeRenderer();
			postMessage("engine-worker: ShapeRenderer constructed");

			proceduralTexture = buildProceduralTexture(256, 256);
			postMessage("engine-worker: procedural Texture constructed (" + proceduralTexture.getWidth()
					+ "x" + proceduralTexture.getHeight() + ")");

			openMpqDataSources();

			tryConstructEngineGame();

			// Drive the engine's libGDX lifecycle. resize() once now so screens
			// pick up correct dimensions on their first render() call.
			if (realEngine != null) {
				try {
					realEngine.resize(graphics.getWidth(), graphics.getHeight());
					postMessage("engine-worker: realEngine.resize(" + graphics.getWidth() + ", "
							+ graphics.getHeight() + ") OK");
				}
				catch (final Throwable t) {
					postMessage("engine-worker: realEngine.resize FAILED — " + t);
				}
				launchRealMenu();
			}

			startRafLoop(EngineWorkerMain::renderFrame);
		}
		catch (final Throwable t) {
			// Avoid t.getClass().getSimpleName() — TeaVM doesn't always carry
			// the class-name metadata needed for getSimpleName, and a missing
			// name there NPEs inside the catch block, hiding the real error.
			postMessage("engine-worker: STARTUP ERROR " + t);
			t.printStackTrace();
		}
	}

	private static double hue;

	private static boolean frameErrorReported;
	private static double lastStatsPostedMs;

	private static void renderFrame(final double timestampMs) {
		try {
			graphics.onFrame(timestampMs);
			if ((timestampMs - lastStatsPostedMs) >= 500) {
				lastStatsPostedMs = timestampMs;
				postEngineStats(graphics.getFramesPerSecond());
			}
			input.processEvents((long) (timestampMs * 1_000_000L));
			app.runPending();
			activatePendingReplica();
			dispatchPendingWeWarMap();
			dispatchPendingWeWarRelayMap();
			dispatchPendingWeWarBrowserMap();

			// Logical dims here; HiDpiWebGL30 scales to back buffer.
			Gdx.gl.glViewport(0, 0, graphics.getWidth(), graphics.getHeight());
			Gdx.gl.glClearColor(0f, 0f, 0f, 1f);
			Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);

			if (realEngine != null) {
				// Game.render() delegates to the current Screen.render(deltaTime).
				realEngine.render();
			}
		}
		catch (final Throwable t) {
			// Throttle frame errors — a per-frame failure would otherwise
			// drown the HUD.
			if (!frameErrorReported) {
				frameErrorReported = true;
				postMessage("engine-worker: FRAME ERROR (first occurrence, suppressing further) — " + t);
				t.printStackTrace();
			}
		}
	}

	/** warsmash.ini priority order. Later entries override earlier ones. */
	private static final String[] MAIN_MPQS = {
			"war3.mpq",
			"war3local.mpq",
			"war3x.mpq",
			"war3xlocal.mpq",
	};

	/**
	 * Opens the four main-game MPQs from OPFS {@code /w3} via
	 * {@link OpfsBridge}'s SAH machinery, wraps them in a
	 * {@link CompoundDataSource}, and installs that as {@link Gdx#files}.
	 *
	 * <p>Movies/Deprecated MPQs in /w3 are skipped — they're either Blizzard
	 * video containers (not real MPQs) or not on the engine's read path.
	 *
	 * <p>If {@code /w3} is empty (build dropped it after extraction in an
	 * earlier session), this falls through with a HUD note and {@code Gdx.files}
	 * stays null.
	 */
	private static void openMpqDataSources() {
		final String[] available = OpfsBridge.findMpqFiles();
		if (available.length == 0) {
			postMessage("engine-worker: no MPQs in /w3 — using platform resource service when available");
		}
		else {
			postMessage("engine-worker: /w3 has " + available.length + " .mpq files; mounting main 4 in priority order");
		}

		final java.util.List<DataSource> sources = new java.util.ArrayList<>();
		for (final String wanted : MAIN_MPQS) {
			final String mpqPath = findByBaseName(available, wanted);
			if (mpqPath == null) {
				postMessage("engine-worker:   missing " + wanted + " — skipping");
				continue;
			}
			try {
				OpfsBridge.openMpqHandle(mpqPath);
				final OpfsSeekableByteChannel channel = new OpfsSeekableByteChannel(mpqPath);
				final MPQArchive archive = new MPQArchive(channel);
				final MpqDataSource source = new MpqDataSource(archive, channel);
				sources.add(source);
				final int listfile = source.getListfile() == null ? -1 : source.getListfile().size();
				postMessage("engine-worker:   mounted " + mpqPath + " (" + listfile + " entries)");
			}
			catch (final Throwable t) {
				postMessage("engine-worker:   " + mpqPath + ": OPEN FAILED — " + t);
			}
		}
		// Engine-internal assets first (warsmash.ini, ability JSONs, etc.) —
		// the gdx-teavm asset bundle equivalent for our worker. Fetched in
		// engine-worker-boot.js via the preload.txt manifest.
		final InMemoryDataSource engineAssets = preloadEngineAssets();

		// Loose .w3x/.w3m files in /w3/Maps/ aren't inside any MPQ — Blizzard's
		// installer drops stock maps as files alongside the MPQs. Preload them
		// into an in-memory layer so War3Map / MapListContainer can open them
		// without async-await machinery. Bytes are tens of MB total at most;
		// negligible next to the existing main-thread preload we're replacing.
		final InMemoryDataSource looseMaps = sources.isEmpty() ? null : preloadLooseMaps();
		final RemoteResourceDataSource remoteResources = new RemoteResourceDataSource();
		final java.util.List<DataSource> all = new java.util.ArrayList<>();
		if (engineAssets != null) all.add(engineAssets);
		all.addAll(sources);
		if (remoteResources.isAvailable()) {
			all.add(remoteResources);
		}
		if (looseMaps != null) {
			all.add(looseMaps);
		}
		weWarMapSource = new InMemoryDataSource(new java.util.LinkedHashMap<>());
		all.add(weWarMapSource);
		final DataSource compound = (all.size() == 1) ? all.get(0) : new CompoundDataSource(all);
		gameDataSource = compound;
		Gdx.files = new WorkerFiles(compound);
		postMessage("engine-worker: Gdx.files wired (" + sources.size() + " MPQs"
				+ (remoteResources.isAvailable() ? " + " + remoteResources.getListfile().size() + " remote resources" : "")
				+ (looseMaps == null ? "" : " + " + looseMaps.getListfile().size() + " loose files") + ")");
	}

	/**
	 * First contact with the real engine entry point in worker context. Pulls
	 * {@link com.etheller.warsmash.html.WebWarsmashGame} into the TeaVM
	 * reachability graph so we can see which classes (if any) come back as
	 * unresolved, then attempts the constructor.
	 *
	 * <p>Deliberately not calling {@code create()} yet — that path runs
	 * {@code tryReadExtractedSample} which uses {@code MainOpfsBridge}'s
	 * window-only async OPFS readers. Need to either swap that for OPFS
	 * worker-side reads or guard it before {@code create()} is safe to call
	 * from worker context. Constructor side-effects are field assignments
	 * only, so this is the cheap test.
	 */
	private static com.etheller.warsmash.html.WebWarsmashGame realEngine;
	private static DataSource gameDataSource;

	/**
	 * Skip past WebMapBootScreen (which loops forever scanning a non-existent
	 * /extracted) and put the engine straight onto the real WC3 menu using
	 * our MPQ-backed compound DataSource. The menu's constructor reaches into
	 * lots of engine subsystems — this is the deepest stress-test of "engine
	 * in worker" we can run with the existing code.
	 */
	private static void launchRealMenu() {
		try {
			postMessage("engine-worker: bypassing WebMapBootScreen, launching WarsmashGdxMenuScreen…");
			final com.etheller.warsmash.units.DataTable warsmashIni =
					new com.etheller.warsmash.units.DataTable(com.etheller.warsmash.util.StringBundle.EMPTY);
			try (java.io.InputStream in = Gdx.files.internal("warsmash.ini").read()) {
				warsmashIni.readTXT(in, true);
			}
			realMenuScreen = new com.etheller.warsmash.WarsmashGdxMenuScreen(
					warsmashIni, realEngine, gameDataSource);
			realEngine.setScreen(realMenuScreen);
			postMessage("engine-worker: setScreen(WarsmashGdxMenuScreen) returned");
			dispatchPendingWeWarMap();
			dispatchPendingWeWarRelayMap();
			dispatchPendingWeWarBrowserMap();
		}
		catch (final Throwable t) {
			postMessage("engine-worker: real-menu launch FAILED — " + t);
			t.printStackTrace();
		}
	}

	private static void tryConstructEngineGame() {
		try {
			postMessage("engine-worker: constructing real WebWarsmashGame...");
			realEngine = new com.etheller.warsmash.html.WebWarsmashGame();
			postMessage("engine-worker: ctor returned");

			postMessage("engine-worker: calling realEngine.create()...");
			realEngine.create();
			postMessage("engine-worker: create() returned cleanly");
			com.etheller.warsmash.MapScreenFactory.register((viewer, screenManager, menuScreen, uiOrderListener) -> {
				if (!authoritativeReplicaRequested) {
					return new com.etheller.warsmash.WarsmashGdxMapScreen(viewer, screenManager, menuScreen,
							uiOrderListener);
				}
				// MapScreen.show() initializes render type data and creates placed units.
				// The factory itself runs before show(), so enabling the replica here would
				// apply the first network snapshot against a half-built viewer.
				pendingReplicaViewer = viewer;
				return new com.etheller.warsmash.WarsmashGdxMapScreen(viewer, screenManager, menuScreen,
						new AuthoritativeReplicaOrderListener(viewer));
			});
		}
		catch (final Throwable t) {
			postMessage("engine-worker: real-engine boot FAILED — " + t);
			t.printStackTrace();
		}
	}

	/**
	 * Pulls the engine-bundled assets that {@code engine-worker-boot.js} fetched
	 * via the gdx-teavm preload manifest into an in-memory layer. Same files
	 * that {@code Gdx.files.internal(...)} would resolve on the main-thread
	 * build via the gdx-teavm asset loader — warsmash.ini, ability JSONs,
	 * resource icons, etc.
	 */
	private static InMemoryDataSource preloadEngineAssets() {
		final String[] paths = EngineAssetsBridge.paths();
		if (paths.length == 0) {
			postMessage("engine-worker: no engine assets fetched (preload.txt missing?)");
			return null;
		}
		final java.util.Map<String, byte[]> map = new java.util.LinkedHashMap<>();
		long total = 0;
		for (final String p : paths) {
			final byte[] bytes = EngineAssetsBridge.read(p);
			if (bytes != null) {
				map.put(p, bytes);
				total += bytes.length;
			}
		}
		postMessage("engine-worker: preloaded " + map.size() + " engine assets ("
				+ (total / 1024) + " KB)");
		return new InMemoryDataSource(map);
	}

	/**
	 * Loads stock map files (.w3x, .w3m) and the listfile-less few-and-far
	 * loose assets that ship in /w3 outside of any MPQ. Preloaded into
	 * memory because the engine reads them synchronously and OPFS reads from
	 * worker context outside TeaVM threading need SAH per-call (slower for
	 * the kind of map enumeration the menu does).
	 */
	private static InMemoryDataSource preloadLooseMaps() {
		final String[] all = OpfsBridge.listUnder("Maps/");
		if (all.length == 0) {
			postMessage("engine-worker: no loose Maps/ files in /w3");
			return null;
		}
		final java.util.Map<String, byte[]> bytesByPath = new java.util.LinkedHashMap<>();
		long totalBytes = 0;
		int loaded = 0;
		int skipped = 0;
		for (final String path : all) {
			final String lower = path.toLowerCase(java.util.Locale.ROOT);
			if (!lower.endsWith(".w3x") && !lower.endsWith(".w3m")) {
				skipped++;
				continue;
			}
			try {
				final byte[] bytes = OpfsBridge.readFull(path);
				// Store under BOTH the full OPFS path and the bare basename.
				// MapListContainer filters its display list to keys that
				// contain no slash/backslash — i.e. bare filenames — so the
				// basename copy is what makes maps appear in the menu. The
				// full-path copy keeps subdirectory lookups working for
				// anything that addresses maps by their MPQ-internal path.
				bytesByPath.put(path, bytes);
				final int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
				if (slash >= 0) {
					bytesByPath.put(path.substring(slash + 1), bytes);
				}
				totalBytes += bytes.length;
				loaded++;
			}
			catch (final Throwable t) {
				postMessage("engine-worker: skipping " + path + ": " + t);
			}
		}
		postMessage("engine-worker: preloaded " + loaded + " loose maps ("
				+ (totalBytes / 1024 / 1024) + " MB) from /w3, skipped " + skipped + " non-maps");
		return new InMemoryDataSource(bytesByPath);
	}

	private static String findByBaseName(final String[] paths, final String wantedLower) {
		for (final String p : paths) {
			final int slash = p.lastIndexOf('/');
			final String base = (slash == -1) ? p : p.substring(slash + 1);
			if (base.toLowerCase(java.util.Locale.ROOT).equals(wantedLower)) {
				return p;
			}
		}
		return null;
	}

	/**
	 * Builds a {@link Texture} without going through any image-decode path.
	 * Allocates a blank {@link Pixmap}, writes RGBA pixels via
	 * {@link Pixmap#drawPixel(int, int, int)}, then uploads it. If
	 * {@code new Pixmap(...)} reaches DOM-bound code in libGDX-TeaVM (e.g. via
	 * a backing {@code BufferedImage}), this will be the failure point.
	 */
	private static Texture buildProceduralTexture(final int width, final int height) {
		final Pixmap pixmap = new Pixmap(width, height, Format.RGBA8888);
		try {
			for (int y = 0; y < height; y++) {
				for (int x = 0; x < width; x++) {
					final float u = x / (float) width;
					final float v = y / (float) height;
					final int r = (int) (255 * 0.5f * (1f + Math.sin(u * 12.566f)));
					final int g = (int) (255 * 0.5f * (1f + Math.sin(v * 12.566f)));
					final int b = (int) (255 * 0.5f * (1f + Math.sin((u + v) * 6.283f)));
					final int rgba = ((r & 0xFF) << 24) | ((g & 0xFF) << 16) | ((b & 0xFF) << 8) | 0xFF;
					pixmap.drawPixel(x, y, rgba);
				}
			}
			return new Texture(pixmap);
		}
		finally {
			pixmap.dispose();
		}
	}

	// ----- JS bridges -----

	@JSBody(params = { "msg" }, script = "self.postMessage(msg);")
	public static native void postMessage(String msg);

	@JSBody(params = { "fps" }, script = "self.postMessage({kind:'wewar-engine-stats', fps:fps});")
	private static native void postEngineStats(int fps);

	/**
	 * Hooks into the early message buffer set up by engine-worker-boot.js.
	 * Direct {@code self.addEventListener('message', ...)} won't catch the
	 * init message — main thread posts it before wasm instantiation finishes,
	 * so by the time TeaVM's main() runs the message task has already fired
	 * into a worker with no listener and been dropped.
	 */
	@JSBody(params = { "cb" },
			script = "self.__installMessageHandler(function(d) {"
					+ "  if (!d) return;"
					+ "  if (d.kind === 'init')    { cb(d); return; }"
					+ "  if (d.kind === 'pointer') { if (self.__onPointer) self.__onPointer(d.name, d.x|0, d.y|0, d.button|0); return; }"
					+ "  if (d.kind === 'key')     { if (self.__onKey)     self.__onKey(d.name, d.keycode|0, d.ch || ''); return; }"
					+ "  if (d.kind === 'scroll')  { if (self.__onScroll)  self.__onScroll(+d.dx, +d.dy); return; }"
					+ "  if (d.kind === 'resize')  { if (self.__onResize)  self.__onResize(d.cssWidth|0, d.cssHeight|0, d.pixelWidth|0, d.pixelHeight|0); return; }"
					+ "  if (d.kind === 'wewar-load-map') { if (self.__onWeWarMap) self.__onWeWarMap(String(d.json || ''), d.localPlayerIndex|0, d.authoritative === true); return; }"
					+ "  if (d.kind === 'wewar-start-relay-map') { if (self.__onWeWarRelayMap) self.__onWeWarRelayMap(String(d.json || ''), d.localPlayerIndex|0, String(d.sessionToken || '0'), d.serverSlot|0, Array.isArray(d.serverSlots) ? d.serverSlots.join(',') : ''); return; }"
					+ "  if (d.kind === 'wewar-start-browser-host-map') { if (self.__onWeWarBrowserHostMap) self.__onWeWarBrowserHostMap(String(d.json || ''), d.localPlayerIndex|0, String(d.sessionToken || '0'), d.serverSlot|0, Array.isArray(d.serverSlots) ? d.serverSlots.join(',') : '', Array.isArray(d.sessionTokens) ? d.sessionTokens.join(',') : ''); return; }"
					+ "  if (d.kind === 'wewar-start-browser-joiner-map') { if (self.__onWeWarBrowserJoinerMap) self.__onWeWarBrowserJoinerMap(String(d.json || ''), d.localPlayerIndex|0, String(d.sessionToken || '0'), d.serverSlot|0, Array.isArray(d.serverSlots) ? d.serverSlots.join(',') : '', String(d.hostPeerId || ''), Array.isArray(d.sessionTokens) ? d.sessionTokens.join(',') : ''); return; }"
					+ "  if (d.kind === 'wewar-net-frame') { if (self.__onWeWarRelayFrame) self.__onWeWarRelayFrame(d.bytes || new Int8Array(0)); return; }"
					+ "  if (d.kind === 'wewar-authority-snapshot') { if (self.__onWeWarSnapshot) self.__onWeWarSnapshot(JSON.stringify(d.snapshot || d)); return; }"
					+ "});")
	private static native void registerInitHandler(InitCallback cb);

	@org.teavm.jso.JSFunctor
	interface InitCallback extends JSObject {
		void accept(JSObject init);
	}

	/**
	 * Wires {@code self.__onPointer} / {@code __onKey} / {@code __onScroll}
	 * to forward into {@link WorkerInput}. The {@link #registerInitHandler}
	 * script above calls these globals for every incoming message; we install
	 * them once at startup. Done as JSO functor bridges (not @JSBody) so
	 * the worker scope holds direct references to the Java methods.
	 */
	private static void registerEventHandlers() {
		setOnPointer((name, x, y, button) -> input.postPointer(name, x, y, button));
		setOnKey((name, keycode, chStr) -> {
			final char ch = (chStr == null || chStr.isEmpty()) ? 0 : chStr.charAt(0);
			input.postKey(name, keycode, ch);
		});
		setOnScroll((dx, dy) -> input.postScroll(dx, dy));
		setOnResize(EngineWorkerMain::handleResize);
		setOnWeWarMap(EngineWorkerMain::requestWeWarMap);
		setOnWeWarRelayMap(EngineWorkerMain::requestWeWarRelayMap);
		setOnWeWarBrowserHostMap(EngineWorkerMain::requestWeWarBrowserHostMap);
		setOnWeWarBrowserJoinerMap(EngineWorkerMain::requestWeWarBrowserJoinerMap);
		setOnWeWarRelayFrame(com.etheller.warsmash.html.network.PlatformRelayClient::receive);
		setOnWeWarSnapshot(EngineWorkerMain::requestAuthoritySnapshot);
	}

	private static void requestWeWarMap(final String json, final int localPlayerIndex, final boolean authoritative) {
		if ((json == null) || json.trim().isEmpty()) {
			postMessage("engine-worker: rejected empty wewar map");
			return;
		}
		app.postRunnable(() -> {
			try {
				com.etheller.warsmash.parsers.wewar.WeWarMapData.fromJson(gameDataSource, json);
				pendingWeWarMapJson = json;
				pendingWeWarLocalPlayerIndex = Math.max(0, localPlayerIndex);
				authoritativeReplicaRequested = authoritative;
				activeReplica = null;
				pendingReplicaViewer = null;
				pendingAuthoritySnapshots.clear();
				pendingAuthorityHasFullSnapshot = false;
				postMessage("engine-worker: wewar map validated");
				dispatchPendingWeWarMap();
			}
			catch (final Throwable t) {
				postMessage("engine-worker: wewar map rejected — " + t);
			}
		});
	}

	private static void requestWeWarRelayMap(final String json, final int localPlayerIndex,
			final String sessionToken, final int serverSlot, final String serverSlots) {
		if ((json == null) || json.trim().isEmpty()) {
			postMessage("engine-worker: rejected empty relay wewar map");
			return;
		}
		app.postRunnable(() -> {
			try {
				com.etheller.warsmash.parsers.wewar.WeWarMapData.fromJson(gameDataSource, json);
				pendingWeWarRelayMapJson = json;
				pendingWeWarRelayLocalPlayerIndex = Math.max(0, localPlayerIndex);
				pendingWeWarRelaySessionToken = (sessionToken == null || sessionToken.isEmpty()) ? "0" : sessionToken;
				pendingWeWarRelayServerSlot = Math.max(0, serverSlot);
				pendingWeWarRelayServerSlots = serverSlots == null ? "" : serverSlots;
				pendingWeWarMapJson = null;
				authoritativeReplicaRequested = false;
				activeReplica = null;
				pendingReplicaViewer = null;
				pendingAuthoritySnapshots.clear();
				pendingAuthorityHasFullSnapshot = false;
				postMessage("engine-worker: relay wewar map validated");
				dispatchPendingWeWarRelayMap();
			}
			catch (final Throwable t) {
				postMessage("engine-worker: relay wewar map rejected — " + t);
			}
		});
	}

	private static void requestWeWarBrowserHostMap(final String json, final int localPlayerIndex,
			final String sessionToken, final int serverSlot, final String serverSlots, final String sessionTokens) {
		requestWeWarBrowserMap(json, true, "", localPlayerIndex, sessionToken, serverSlot, serverSlots, sessionTokens);
	}

	private static void requestWeWarBrowserJoinerMap(final String json, final int localPlayerIndex,
			final String sessionToken, final int serverSlot, final String serverSlots,
			final String hostPeerId, final String sessionTokens) {
		requestWeWarBrowserMap(json, false, hostPeerId, localPlayerIndex, sessionToken, serverSlot, serverSlots, sessionTokens);
	}

	private static void requestWeWarBrowserMap(final String json, final boolean host, final String hostPeerId,
			final int localPlayerIndex, final String sessionToken, final int serverSlot,
			final String serverSlots, final String sessionTokens) {
		if ((json == null) || json.trim().isEmpty()) {
			postMessage("engine-worker: rejected empty browser-host wewar map");
			return;
		}
		app.postRunnable(() -> {
			try {
				com.etheller.warsmash.parsers.wewar.WeWarMapData.fromJson(gameDataSource, json);
				pendingWeWarBrowserMapJson = json;
				pendingWeWarBrowserHost = host;
				pendingWeWarBrowserHostPeerId = hostPeerId == null ? "" : hostPeerId;
				pendingWeWarBrowserSessionToken = (sessionToken == null || sessionToken.isEmpty()) ? "0" : sessionToken;
				pendingWeWarBrowserServerSlot = Math.max(0, serverSlot);
				pendingWeWarBrowserServerSlots = serverSlots == null ? "" : serverSlots;
				pendingWeWarBrowserSessionTokens = sessionTokens == null ? "" : sessionTokens;
				pendingWeWarRelayMapJson = null;
				pendingWeWarMapJson = null;
				authoritativeReplicaRequested = false;
				activeReplica = null;
				pendingReplicaViewer = null;
				pendingAuthoritySnapshots.clear();
				pendingAuthorityHasFullSnapshot = false;
				postMessage("engine-worker: browser-host wewar map validated");
				dispatchPendingWeWarBrowserMap();
			}
			catch (final Throwable t) {
				postMessage("engine-worker: browser-host wewar map rejected — " + t);
			}
		});
	}

	private static void activatePendingReplica() {
		if (pendingReplicaViewer == null) {
			return;
		}
		final com.etheller.warsmash.viewer5.handlers.w3x.War3MapViewer viewer = pendingReplicaViewer;
		pendingReplicaViewer = null;
		activeReplica = viewer.enableAuthoritativeReplicaMode();
		postMessage("engine-worker: replaying " + pendingAuthoritySnapshots.size()
				+ " authority snapshots (full=" + pendingAuthorityHasFullSnapshot + ")");
		for (final String snapshot : pendingAuthoritySnapshots) {
			activeReplica.applySnapshot(snapshot);
		}
		pendingAuthoritySnapshots.clear();
		pendingAuthorityHasFullSnapshot = false;
		postMessage("engine-worker: authoritative render replica enabled after map UI initialization");
	}

	private static void requestAuthoritySnapshot(final String json) {
		app.postRunnable(() -> {
			try {
				if (activeReplica != null) {
					activeReplica.applySnapshot(json);
				}
				else {
					final boolean fullSnapshot = new com.badlogic.gdx.utils.JsonReader().parse(json)
							.getBoolean("full", false);
					if (fullSnapshot) {
						// A full snapshot is the only safe base for the following deltas. Map
						// initialization can outlive high-frequency network ticks, so keep only
						// this base plus the latest delta instead of replaying stale startup
						// history before the first rendered frame.
						pendingAuthoritySnapshots.clear();
						pendingAuthorityHasFullSnapshot = true;
					}
					else if (pendingAuthoritySnapshots.size() >= MAX_PENDING_AUTHORITY_SNAPSHOTS) {
						// Keep the full base at index zero while replacing stale deltas with
						// the newest server state. If no full base has arrived yet, retain
						// only the latest delta as a temporary fallback.
						if (pendingAuthorityHasFullSnapshot && pendingAuthoritySnapshots.size() > 1) {
							pendingAuthoritySnapshots.remove(1);
						}
						else {
							pendingAuthoritySnapshots.clear();
						}
					}
					pendingAuthoritySnapshots.add(json);
				}
			}
			catch (final Throwable t) {
				postMessage("engine-worker: authority snapshot rejected — " + t);
			}
		});
	}

	private static void dispatchPendingWeWarMap() {
		if ((pendingWeWarMapJson == null) || (weWarMapSource == null) || (realMenuScreen == null)
				|| (realMenuScreen.getMenuUI() == null)) {
			return;
		}
		final String json = pendingWeWarMapJson;
		pendingWeWarMapJson = null;
		weWarMapSource.put("runtime.wewar.json", json.getBytes(StandardCharsets.UTF_8));
		postMessage("engine-worker: launching wewar map for local player " + pendingWeWarLocalPlayerIndex);
		realMenuScreen.getMenuUI().startMap("runtime.wewar.json");
	}

	private static void dispatchPendingWeWarRelayMap() {
		if ((pendingWeWarRelayMapJson == null) || (weWarMapSource == null) || (realMenuScreen == null)
				|| (realMenuScreen.getMenuUI() == null)) {
			return;
		}
		final String json = pendingWeWarRelayMapJson;
		final String sessionToken = pendingWeWarRelaySessionToken;
		final int serverSlot = pendingWeWarRelayServerSlot;
		final String serverSlots = pendingWeWarRelayServerSlots;
		pendingWeWarRelayMapJson = null;
		pendingWeWarRelaySessionToken = null;
		pendingWeWarRelayServerSlots = null;
		weWarMapSource.put("runtime.wewar.json", json.getBytes(StandardCharsets.UTF_8));
		final IntIntMap serverSlotToMapSlot = new IntIntMap();
		final IntIntMap mapSlotToServerSlot = new IntIntMap();
		boolean hasSlot = false;
		if (serverSlots != null && !serverSlots.isEmpty()) {
			final String[] parts = serverSlots.split(",");
			for (final String part : parts) {
				try {
					final int slot = Integer.parseInt(part.trim());
					serverSlotToMapSlot.put(slot, slot);
					mapSlotToServerSlot.put(slot, slot);
					hasSlot = true;
				}
				catch (final NumberFormatException ignored) {
				}
			}
		}
		if (!hasSlot) {
			serverSlotToMapSlot.put(serverSlot, pendingWeWarRelayLocalPlayerIndex);
			mapSlotToServerSlot.put(pendingWeWarRelayLocalPlayerIndex, serverSlot);
		}
		postMessage("engine-worker: launching relay wewar map for server slot " + serverSlot);
		realMenuScreen.getMenuUI().startMultiplayerGameDirect(
				"runtime.wewar.json",
				parseLong(sessionToken),
				com.etheller.warsmash.html.network.WebGameClientStarter.encodePeerId(
						com.etheller.warsmash.html.network.WebGameClientStarter.PLATFORM_RELAY_HOST_ID),
				0,
				serverSlot,
				serverSlotToMapSlot,
				mapSlotToServerSlot,
				com.etheller.warsmash.networking.MultiplayerLobbyConfig.empty());
	}

	private static void dispatchPendingWeWarBrowserMap() {
		if ((pendingWeWarBrowserMapJson == null) || (weWarMapSource == null) || (realMenuScreen == null)
				|| (realMenuScreen.getMenuUI() == null)) {
			return;
		}
		final String json = pendingWeWarBrowserMapJson;
		final boolean host = pendingWeWarBrowserHost;
		final String hostPeerId = pendingWeWarBrowserHostPeerId;
		final String sessionToken = pendingWeWarBrowserSessionToken;
		final int serverSlot = pendingWeWarBrowserServerSlot;
		final String serverSlots = pendingWeWarBrowserServerSlots;
		final String sessionTokens = pendingWeWarBrowserSessionTokens;
		pendingWeWarBrowserMapJson = null;
		pendingWeWarBrowserHostPeerId = null;
		pendingWeWarBrowserSessionToken = null;
		pendingWeWarBrowserServerSlots = null;
		pendingWeWarBrowserSessionTokens = null;
		weWarMapSource.put("runtime.wewar.json", json.getBytes(StandardCharsets.UTF_8));
		if (host) {
			postMessage("engine-worker: launching browser-hosted wewar map for server slot " + serverSlot);
			com.etheller.warsmash.html.network.WebMultiplayerCoordinator.get()
					.startPlatformHost("runtime.wewar.json", sessionToken, serverSlot, sessionTokens, serverSlots);
		}
		else {
			postMessage("engine-worker: joining browser-hosted wewar map for server slot " + serverSlot
					+ " via host " + hostPeerId);
			com.etheller.warsmash.html.network.WebMultiplayerCoordinator.get()
					.startPlatformJoiner("runtime.wewar.json", hostPeerId, sessionToken, serverSlot, serverSlots);
		}
	}

	private static long parseLong(final String value) {
		try {
			return Long.parseLong(value == null ? "0" : value);
		}
		catch (final NumberFormatException ignored) {
			return 0L;
		}
	}

	/**
	 * Re-size the OffscreenCanvas back buffer + propagate to libGDX. Called
	 * from the main thread's debounced window-resize handler. Skips if dims
	 * haven't changed (cheap guard against duplicate events) or if the engine
	 * isn't constructed yet.
	 */
	private static void handleResize(final int cssW, final int cssH, final int pixelW, final int pixelH) {
		if (graphics == null || offscreenCanvasRef == null) return;
		final int newBackW = (pixelW > 0) ? pixelW : cssW;
		final int newBackH = (pixelH > 0) ? pixelH : cssH;
		if (newBackW == graphics.getBackBufferWidth() && newBackH == graphics.getBackBufferHeight()) {
			return;
		}
		setCanvasSize(offscreenCanvasRef, newBackW, newBackH);
		graphics.onResize(cssW, cssH, newBackW, newBackH);
		if (realEngine != null) {
			try {
				realEngine.resize(graphics.getWidth(), graphics.getHeight());
			}
			catch (final Throwable t) {
				postMessage("engine-worker: realEngine.resize FAILED — " + t);
			}
		}
	}

	@JSBody(params = { "canvas", "w", "h" }, script = "canvas.width = w; canvas.height = h;")
	private static native void setCanvasSize(JSObject canvas, int w, int h);

	@JSBody(params = { "fn" }, script = "self.__onResize = fn;")
	private static native void setOnResize(ResizeHandler fn);

	@org.teavm.jso.JSFunctor
	interface ResizeHandler extends JSObject {
		void accept(int cssWidth, int cssHeight, int pixelWidth, int pixelHeight);
	}

	@JSBody(params = { "fn" }, script = "self.__onPointer = fn;")
	private static native void setOnPointer(PointerHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onKey = fn;")
	private static native void setOnKey(KeyHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onScroll = fn;")
	private static native void setOnScroll(ScrollHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarMap = fn;")
	private static native void setOnWeWarMap(WeWarMapHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarRelayMap = fn;")
	private static native void setOnWeWarRelayMap(WeWarRelayMapHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarBrowserHostMap = fn;")
	private static native void setOnWeWarBrowserHostMap(WeWarBrowserHostMapHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarBrowserJoinerMap = fn;")
	private static native void setOnWeWarBrowserJoinerMap(WeWarBrowserJoinerMapHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarRelayFrame = fn;")
	private static native void setOnWeWarRelayFrame(WeWarRelayFrameHandler fn);

	@JSBody(params = { "fn" }, script = "self.__onWeWarSnapshot = fn;")
	private static native void setOnWeWarSnapshot(WeWarSnapshotHandler fn);

	@org.teavm.jso.JSFunctor
	interface PointerHandler extends JSObject {
		void accept(String name, int x, int y, int button);
	}

	@org.teavm.jso.JSFunctor
	interface KeyHandler extends JSObject {
		void accept(String name, int keycode, String ch);
	}

	@org.teavm.jso.JSFunctor
	interface ScrollHandler extends JSObject {
		void accept(float dx, float dy);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarMapHandler extends JSObject {
		void accept(String json, int localPlayerIndex, boolean authoritative);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarRelayMapHandler extends JSObject {
		void accept(String json, int localPlayerIndex, String sessionToken, int serverSlot, String serverSlots);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarBrowserHostMapHandler extends JSObject {
		void accept(String json, int localPlayerIndex, String sessionToken, int serverSlot,
				String serverSlots, String sessionTokens);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarBrowserJoinerMapHandler extends JSObject {
		void accept(String json, int localPlayerIndex, String sessionToken, int serverSlot,
				String serverSlots, String hostPeerId, String sessionTokens);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarRelayFrameHandler extends JSObject {
		void accept(Int8Array bytes);
	}

	@org.teavm.jso.JSFunctor
	interface WeWarSnapshotHandler extends JSObject {
		void accept(String json);
	}

	/**
	 * Suspend main() until the init message arrives. Dummy String parameter
	 * because zero-arg {@code @Async} natives have been observed to trip
	 * "Cannot read properties of undefined (reading $jsException)" in TeaVM.
	 */
	@Async
	private static native JSObject waitForInit(String dummy);

	@SuppressWarnings("unused")
	private static void waitForInit(final String dummy, final AsyncCallback<JSObject> cb) {
		registerInitHandler(canvas -> cb.complete(canvas));
	}

	@JSBody(params = { "canvas" },
			script = "return canvas.getContext('webgl2', { antialias: false, alpha: false });")
	private static native JSObject getWebGL2Context(JSObject offscreenCanvas);

	@JSBody(params = { "canvas" }, script = "return canvas.width;")
	private static native int canvasWidth(JSObject canvas);

	@JSBody(params = { "canvas" }, script = "return canvas.height;")
	private static native int canvasHeight(JSObject canvas);

	@JSBody(params = { "init" }, script = "return init.canvas;")
	private static native JSObject initCanvas(JSObject init);

	@JSBody(params = { "init" }, script = "return init.cssWidth | 0;")
	private static native int initCssWidth(JSObject init);

	@JSBody(params = { "init" }, script = "return init.cssHeight | 0;")
	private static native int initCssHeight(JSObject init);

	@JSBody(params = { "cb" },
			script = "function tick(t) { cb(t); self.requestAnimationFrame(tick); }"
					+ "self.requestAnimationFrame(tick);")
	private static native void startRafLoop(FrameCallback cb);

	@org.teavm.jso.JSFunctor
	interface FrameCallback extends JSObject {
		void accept(double timestampMs);
	}
}
