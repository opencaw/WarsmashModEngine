/**
 * EnginePage — the orchestrator for the /play route. Auto-boots the
 * engine when assets are staged, so clicking "Play" on the landing
 * page drops the user straight into the game with no intermediate
 * "Play game" click. Only first-time visitors (no install staged)
 * see an upload prompt; once they pick their folder, staging runs
 * and the engine boots immediately on completion.
 *
 * Boot state machine:
 *   loading   — initial OPFS read
 *   no-assets — first-time setup card with folder picker
 *   staging   — upload progress bar
 *   running   — engine alive (canvas + splash visible underneath)
 *
 * Map management (the previous "Manage maps" button) lives at
 * /assets now; /play is purely "I want to play right now".
 *
 * Multiplayer integration: a couple of globals are exposed so the
 * /multiplayer page can drive engine boot remotely:
 *   window.__startEngine()   — kick off the engine, equivalent to
 *                              what the auto-boot path does
 *   window.__engineStarted() — has the engine been booted?
 *   window.__attachWorker(w) — multiplayer page hooks the engine
 *                              worker for postMessage routing
 *
 * The desync overlay is rendered here too so it can sit above the
 * canvas without a separate root.
 */
import { useCallback, useEffect, useRef, useState } from 'preact/hooks';
import {
  formatSummary, hasStagedAssets,
  readIndex, stageFiles, summarizeIndex, writeIndex,
  type IndexSummary,
} from '../lib/assetStaging';
import { bootEngineWorker, type EngineHandle, type ResourceSource } from '../lib/engineBoot';
import {
  attachEngineWorker, consumeStartPayload, getLobbyState,
  type StartPayload,
} from '../lib/lobbyClient';
import { clearOpfs, installEngineWorkerGlobals } from '../lib/opfs';
import { acquireWakeLock, installWakeLockReacquire } from '../lib/wakeLock';
import DesyncOverlay, { type DesyncReportPayload } from './DesyncOverlay';

type BootState = 'loading' | 'choose-source' | 'no-assets' | 'staging' | 'running';

declare global {
  interface Window {
    __startEngine?: () => void;
    __engineStarted?: () => boolean;
    __attachWorker?: (w: Worker) => void;
  }
}

interface Props {
  /** id of the canvas element rendered by the host Astro page. */
  canvasId?: string;
  /** id of the splash element rendered by the host Astro page. */
  splashId?: string;
  /** id of the canvas wrapper element (toggles between display:none/flex). */
  canvasWrapId?: string;
}

export default function EnginePage({
  canvasId = 'canvas',
  splashId = 'splash',
  canvasWrapId = 'canvas-wrap',
}: Props) {
  const [boot, setBoot] = useState<BootState>('loading');
  const [summary, setSummary] = useState<IndexSummary>({ fileCount: 0, mpqCount: 0, mapCount: 0, totalBytes: 0 });
  const [serverResources, setServerResources] = useState<PlatformResourceSummary | null>(null);
  const [localSummary, setLocalSummary] = useState<IndexSummary | null>(null);
  const [statusMsg, setStatusMsg] = useState('');
  const [errorMsg, setErrorMsg] = useState('');
  const [progressPct, setProgressPct] = useState(0);
  const [desync, setDesync] = useState<DesyncReportPayload | null>(null);
  const engineHandle = useRef<EngineHandle | null>(null);
  const sessionDirty = useRef(false);
  /** Multiplayer start payload waiting to be forwarded to the engine
   *  worker once it reaches the menu screen. Populated either via
   *  consumeStartPayload (post-nav from /multiplayer) or via the lobby
   *  module's onStartFromHost firing while /play is already loaded. */
  const queuedMpStart = useRef<StartPayload | null>(null);
  const selectedResourceSource = useRef<ResourceSource>('local');
  /** Guards onPlay against being called twice (e.g. from auto-boot
   *  AND from a manual click). */
  const bootInFlight = useRef(false);

  // Splash control — imperative because the splash element lives in
  // the Astro server-rendered tree, not inside this component.
  const showSplash = useCallback(() => {
    const el = document.getElementById(splashId);
    if (el) el.style.display = 'flex';
  }, [splashId]);
  const hideSplash = useCallback(() => {
    const el = document.getElementById(splashId);
    if (el) el.style.display = 'none';
  }, [splashId]);

  function queuePendingMultiplayerStart() {
    const mpPayload = consumeStartPayload();
    if (mpPayload) {
      queuedMpStart.current = mpPayload;
      (window as any).__mpPendingStart = true;
    }
  }

  // ---- Init: install globals, purge legacy state, auto-boot if ready ----
  useEffect(() => {
    let cancelled = false;
    console.log('[EnginePage] hydrated, beginning init.');
    installEngineWorkerGlobals();
    installWakeLockReacquire(() => sessionDirty.current || boot === 'running');

    (async () => {
      try {
        const supportsOpfs = Boolean('storage' in navigator && navigator.storage.getDirectory);
        if (supportsOpfs) {
          await purgeLegacyExtractedDir();
          if (cancelled) return;
        }

        const platformResources = await platformResourceSummary();
        if (cancelled) return;
        setServerResources(platformResources.available ? platformResources : null);

        let stagedSummary: IndexSummary | null = null;
        if (supportsOpfs && hasStagedAssets()) {
          const idx = readIndex();
          stagedSummary = summarizeIndex(idx);
          setSummary(stagedSummary);
          setLocalSummary(stagedSummary);
        }
        else {
          setLocalSummary(null);
        }

        // Stash any pending multiplayer payload BEFORE booting so the
        // engine worker picks it up on its first menu-ready event.
        queuePendingMultiplayerStart();

        if (platformResources.available) {
          selectedResourceSource.current = 'server';
          setSummary(platformResourceSummaryToIndex(platformResources));
          setStatusMsg(stagedSummary?.mapCount
            ? '检测到服务器资源和本地资源，请选择本次启动使用哪一份。'
            : '检测到服务器内置资源，可以直接启动，不需要上传本地文件。');
          setBoot('choose-source');
        }
        else if (!supportsOpfs) {
          setErrorMsg('当前浏览器不支持本地资源上传；请换用支持 OPFS 的浏览器，或先在服务器配置资源。');
          setBoot('no-assets');
        }
        else if (stagedSummary) {
          if (stagedSummary.mapCount > 0) {
            selectedResourceSource.current = 'local';
            console.log('[EnginePage] staged assets present, auto-booting engine.');
            await tryBootEngine('local');
          }
          else {
            // Edge case: assets staged but no .w3x/.w3m. User must
            // re-pick a folder that includes a stock map.
            setStatusMsg('本地资源里没有地图文件。请重新选择包含默认地图的 Warcraft III 文件夹。');
            setBoot('no-assets');
          }
        }
        else {
          setStatusMsg('没有检测到服务器资源。请选择本地 Warcraft III 文件夹完成首次资源准备。');
          setBoot('no-assets');
        }
      }
      catch (err) {
        console.error('[EnginePage] init failed:', err);
        setErrorMsg('初始化失败：' + msg(err));
        setBoot('no-assets');
      }
    })();
    return () => { cancelled = true; };
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // ---- Expose engine-control globals for /multiplayer to call ----
  useEffect(() => {
    window.__startEngine = () => { void tryBootEngine(selectedResourceSource.current); };
    window.__engineStarted = () => boot === 'running';
    return () => {
      delete window.__startEngine;
      delete window.__engineStarted;
    };
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [boot]);

  // ---- File pick → staging → auto-boot on completion ----
  async function onDirectoryPick(e: Event) {
    const input = e.currentTarget as HTMLInputElement;
    const files = input.files;
    if (!files || !files.length) return;
    await runStaging(Array.from(files), 'directory', /*replace*/ true);
    input.value = '';
  }

  async function runStaging(files: File[], mode: 'directory' | 'files', replace: boolean) {
    setErrorMsg('');
    setBoot('staging');
    setProgressPct(0);
    setStatusMsg('');
    let success = false;
    try {
      const result = await stageFiles(files, {
        mode,
        replaceExisting: replace,
        sessionDirty: sessionDirty.current,
        onProgress: (p) => {
          const pct = p.totalBytes ? (p.bytes / p.totalBytes) * 100 : 100;
          setProgressPct(pct);
          const mb = (p.bytes / 1048576).toFixed(1);
          const totalMb = (p.totalBytes / 1048576).toFixed(1);
          setStatusMsg(`${p.done}/${p.total}  ${mb} / ${totalMb} MB  (${p.currentName})`);
        },
      });
      sessionDirty.current = true;
      setSummary(result.summary);
      setLocalSummary(result.summary);
      selectedResourceSource.current = 'local';
      setStatusMsg(`已准备 ${result.staged} 个文件（${(result.totalBytes / 1048576).toFixed(1)} MB），耗时 ${result.durationSeconds.toFixed(1)} 秒。`);
      success = true;
    }
    catch (err) {
      setErrorMsg('资源准备失败：' + msg(err));
    }
    finally {
      if (!success && replace) sessionDirty.current = false;
      const idx = readIndex();
      const s = summarizeIndex(idx);
      setSummary(s);
      setLocalSummary(s.fileCount > 0 ? s : null);
      if (success && s.mapCount > 0) {
        // Auto-boot now that we have what we need.
        await tryBootEngine('local');
      }
      else if (success && s.mapCount === 0) {
        setStatusMsg('没有包含地图文件。请重新选择包含默认地图（例如 Echo Isles）的文件夹。');
        setBoot('no-assets');
      }
      else {
        setBoot('no-assets');
      }
    }
  }

  // ---- Engine boot ----
  async function tryBootEngine(resourceSource: ResourceSource = selectedResourceSource.current) {
    if (bootInFlight.current) return;
    if (boot === 'running') return;
    bootInFlight.current = true;
    selectedResourceSource.current = resourceSource;
    console.log('[EnginePage] tryBootEngine starting.');

    setBoot('running');
    setErrorMsg('');
    acquireWakeLock();

    const wrap = document.getElementById(canvasWrapId);
    if (wrap) wrap.style.display = 'flex';
    showSplash();

    const canvas = document.getElementById(canvasId);
    if (!(canvas instanceof HTMLCanvasElement)) {
      setErrorMsg(`没有找到画布元素 #${canvasId}。`);
      setBoot(serverResources || localSummary?.mapCount ? 'choose-source' : 'no-assets');
      hideSplash();
      if (wrap) wrap.style.display = 'none';
      bootInFlight.current = false;
      return;
    }
    if (typeof OffscreenCanvas === 'undefined' || typeof canvas.transferControlToOffscreen !== 'function') {
      setErrorMsg('当前浏览器不支持 OffscreenCanvas，无法启动游戏渲染。');
      setBoot(serverResources || localSummary?.mapCount ? 'choose-source' : 'no-assets');
      hideSplash();
      if (wrap) wrap.style.display = 'none';
      bootInFlight.current = false;
      return;
    }

    try {
      const handle = bootEngineWorker({
        canvas,
        resourceSource,
        // Synchronous hand-off the moment the Worker is constructed.
        // We MUST attach the lobby bridge here (not after the
        // bootEngineWorker call returns) because handle.worker is
        // populated asynchronously inside the lib's loadHowlerOnce
        // callback, and the engine reaches the multiplayer-start
        // path almost instantly. Without this hook the worker boots
        // before main has replayed mp-ready / mp-peer-connected and
        // Java sees no selfId.
        onWorkerReady: (worker) => {
          window.__attachWorker?.(worker);
          if (getLobbyState().lobbyCode) {
            attachEngineWorker(worker);
          }
        },
        onMenuReady: () => {
          // Multiplayer: if a queued start is waiting, fire it now —
          // the engine has built MenuUI and is ready to receive
          // mp-start-as-{host,joiner}. The engine then transitions
          // through WarsmashGdxMenuScreen → WarsmashGdxMapScreen on
          // its own, masked by the splash overlay.
          if (queuedMpStart.current && handle.worker) {
            handle.worker.postMessage(queuedMpStart.current);
            queuedMpStart.current = null;
          }
          // Splash stays up if a multiplayer start is pending — drops
          // once the engine reaches the actual map. Single-player
          // flow drops it here.
          if (!(window as any).__mpPendingStart) {
            hideSplash();
          }
        },
        onMapReached: () => {
          (window as any).__mpInMap = true;
          (window as any).__mpPendingStart = false;
          hideSplash();
        },
        onError: (m) => setErrorMsg(m),
        onWorkerMessage: (data) => {
          if (!data || typeof data !== 'object') return;
          const d = data as { kind?: string };
          if (d.kind === 'mp-desync-report') {
            setDesync({
              turn: (d as any).turn,
              lobbyCode: (window as any).pokiBridgeCurrentLobby?.() ?? undefined,
              selfPeerId: (window as any).pokiBridgeSelfId?.() ?? undefined,
            });
          }
          else if (d.kind === 'mp-desync-combined-report') {
            setDesync(prev => ({
              ...(prev ?? {}),
              turn: (d as any).turn,
              combinedReport: (d as any).combinedReport,
              lobbyCode: prev?.lobbyCode ?? (window as any).pokiBridgeCurrentLobby?.() ?? undefined,
              selfPeerId: prev?.selfPeerId ?? (window as any).pokiBridgeSelfId?.() ?? undefined,
            }));
          }
        },
      });
      // handle.worker is still undefined here — populated inside the
      // loadHowlerOnce callback in the lib. The onWorkerReady hook
      // above is the right attachment point; we just retain the
      // handle object for any later cleanup logic.
      engineHandle.current = handle;
    }
    catch (err) {
      console.error('[EnginePage] Engine boot failed:', err);
      setErrorMsg('游戏启动失败：' + msg(err));
      setBoot(serverResources || localSummary?.mapCount ? 'choose-source' : 'no-assets');
      hideSplash();
      if (wrap) wrap.style.display = 'none';
      bootInFlight.current = false;
    }
  }

  function startWithServerResources() {
    if (!serverResources?.available) return;
    selectedResourceSource.current = 'server';
    setSummary(platformResourceSummaryToIndex(serverResources));
    setStatusMsg('正在使用服务器资源启动……');
    void tryBootEngine('server');
  }

  function startWithLocalResources() {
    if (!localSummary || localSummary.mapCount <= 0) return;
    selectedResourceSource.current = 'local';
    setSummary(localSummary);
    setStatusMsg('正在使用本地资源启动……');
    void tryBootEngine('local');
  }

  const showOverlay = boot !== 'running';

  return (
    <>
      {showOverlay && (
        <div class="boot-overlay">
          <a class="boot-overlay-back" href="../">← 返回首页</a>
          <div class="boot-overlay-card">
            {boot === 'loading' && <p class="boot-status">正在检查可用资源……</p>}

            {boot === 'choose-source' && (
              <>
                <h1>选择资源来源</h1>
                <p>
                  可以直接使用服务器内置资源启动；如果这台浏览器已经上传过本地资源，
                  也可以选择继续使用本地资源。
                </p>
                <div class="row">
                  {serverResources?.available && (
                    <button class="primary" onClick={startWithServerResources}>
                      使用服务器资源
                    </button>
                  )}
                  {localSummary && localSummary.mapCount > 0 && (
                    <button class="secondary" onClick={startWithLocalResources}>
                      使用本地资源
                    </button>
                  )}
                  <a class="btn secondary" href="../assets/">管理 / 上传本地资源</a>
                </div>
                {serverResources?.available && (
                  <div class="boot-summary">服务器资源：{formatPlatformResourceSummary(serverResources)}</div>
                )}
                {localSummary && localSummary.fileCount > 0 && (
                  <div class="boot-summary">本地资源：{formatSummary(localSummary)}</div>
                )}
                {statusMsg && <div class="boot-status">{statusMsg}</div>}
                {errorMsg  && <div class="boot-error">{errorMsg}</div>}
              </>
            )}

            {(boot === 'no-assets' || boot === 'staging') && (
              <>
                <h1>{summary.fileCount > 0 ? '更新本地资源' : '首次资源准备'}</h1>
                <p>
                  游戏可以使用服务器内置资源启动；如果需要使用自己的本地资源，
                  请在浏览器私有存储（OPFS）里准备一份 Warcraft III 文件夹。
                </p>
                <div class="row">
                  <label
                    class={`fakebtn ${summary.fileCount > 0 ? 'secondary' : 'primary'}`}
                    for="dir-input"
                  >
                    {summary.fileCount > 0 ? '重新选择 Warcraft III 文件夹' : '选择 Warcraft III 文件夹'}
                  </label>
                  <input
                    id="dir-input"
                    type="file"
                    /* @ts-expect-error — non-standard but supported in Chromium */
                    webkitdirectory
                    multiple
                    style={{ display: 'none' }}
                    disabled={boot === 'staging'}
                    onChange={onDirectoryPick}
                  />
                  <a class="btn secondary" href="../assets/">管理资源</a>
                </div>
                {boot === 'staging' && (
                  <div class="progress">
                    <div class="progress-bar" style={{ width: progressPct.toFixed(1) + '%' }} />
                  </div>
                )}
                {summary.fileCount > 0 && (
                  <div class="boot-summary">{formatSummary(summary)}</div>
                )}
                {statusMsg && <div class="boot-status">{statusMsg}</div>}
                {errorMsg  && <div class="boot-error">{errorMsg}</div>}
              </>
            )}
          </div>
        </div>
      )}

      <DesyncOverlay
        payload={desync}
        onReload={() => location.reload()}
      />
    </>
  );
}

/** One-time legacy cleanup: the presence of OPFS /extracted/ marks an
 *  install staged by the previous main-thread engine. The old /w3
 *  layout from that era doesn't always boot cleanly under the engine-
 *  worker (esp. on iOS Safari). Wipe and have the user re-pick.
 *  Remove this in a release or two once most users have migrated. */
async function purgeLegacyExtractedDir(): Promise<void> {
  try {
    const root = await navigator.storage.getDirectory();
    let hasLegacy = false;
    try { await root.getDirectoryHandle('extracted'); hasLegacy = true; }
    catch { /* not present */ }
    if (!hasLegacy) return;
    await clearOpfs();
    writeIndex([]);
  }
  catch (e) {
    console.warn('legacy cleanup failed:', e);
  }
}

function msg(err: unknown): string {
  if (err instanceof Error) return err.message;
  return String(err);
}

interface PlatformResourceSummary {
  available: boolean;
  count: number;
  mpqCount: number;
  mapCount: number;
  totalBytes: number;
}

function platformResourceSummaryToIndex(summary: PlatformResourceSummary): IndexSummary {
  return {
    fileCount: summary.count,
    mpqCount: summary.mpqCount,
    mapCount: summary.mapCount,
    totalBytes: summary.totalBytes,
  };
}

function formatPlatformResourceSummary(summary: PlatformResourceSummary): string {
  return `${summary.count} 个文件，${summary.mpqCount} 个 MPQ，${summary.mapCount} 张地图，共 ${formatMb(summary.totalBytes)}。`;
}

function formatMb(bytes: number): string {
  return `${(bytes / 1048576).toFixed(1)} MB`;
}

async function platformResourceSummary(): Promise<PlatformResourceSummary> {
  try {
    const response = await fetch('/api/game-assets/manifest', { cache: 'no-store' });
    if (!response.ok) {
      return { available: false, count: 0, mpqCount: 0, mapCount: 0, totalBytes: 0 };
    }
    const body = await response.json() as {
      resources?: Array<{ path?: string; size?: number }>;
      count?: number;
      paths?: string[];
    };
    const resources = Array.isArray(body.resources) ? body.resources : [];
    const paths = resources.length > 0
      ? resources.map((entry) => String(entry.path || ''))
      : Array.isArray(body.paths) ? body.paths.map(String) : [];
    const count = resources.length || Number(body.count || paths.length || 0);
    const totalBytes = resources.reduce((sum, entry) => sum + Math.max(0, Number(entry.size || 0)), 0);
    const mpqCount = paths.filter((path) => path.toLowerCase().endsWith('.mpq')).length;
    const mapCount = paths.filter((path) => /\.(w3x|w3m)$/i.test(path)).length;
    return {
      available: count > 0,
      count,
      mpqCount,
      mapCount,
      totalBytes,
    };
  }
  catch {
    return { available: false, count: 0, mpqCount: 0, mapCount: 0, totalBytes: 0 };
  }
}
