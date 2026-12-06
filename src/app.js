import { buildView, normalizeLines, positionAt } from './core.js';

/** 被眼镜侧收掉之后，安静多久再自动回来（以前是「整首歌都不回来」）。 */
const SUPPRESS_MS = 20_000;

/**
 * 桥接读不到数据时的宽限：音乐 App 被系统冻结、进程被切走、或偶发一次超时，
 * 都不该立刻把眼镜上的歌词撕掉。保留最后三行，超过这个时长才收页。
 */
const BRIDGE_GRACE_MS = 20_000;

/** 连续被收掉几次才认为用户是主动离开（期间不再抢前台）。 */
const EXIT_BURST = 3;
const EXIT_WINDOW_MS = 30_000;

/**
 * The polling state machine shared by the real app and the simulator tests.
 *
 * 设计原则：眼镜上的画面只有在「确定没有内容可显示」时才收掉。任何一次读不到
 * 数据、任何一次写入被拒，都先当作可恢复的抖动处理。
 */
export function createLyricsApp({
  renderer,
  readLyrics,
  now = Date.now,
  logger = console,
  observe = () => {},
  hideDelayMs = 10_000,
}) {
  let pauseStartedAt = 0;
  let pending = false;
  let disposed = false;
  let suppressUntil = 0;
  let reopenAt = 0;
  let errorSince = 0;
  let recentExits = [];
  let lastSongKey = '';
  let wasPlaying = false;
  /**
   * 宿主把页面收掉之后，同一个 WebView 会话里 createStartUpPageContainer 会一直返回
   * 1（invalid），不管换什么形状、先 shutDown 再建都一样，只有 Even App 重新加载
   * 插件（新会话）才恢复。所以这里不再死循环重建，只做「如实告知 + 等下一次进来」。
   */
  let detached = false;

  function songKey(payload) {
    const first = payload?.lines?.[0]?.b ?? payload?.lines?.[0]?.begin ?? '';
    return `${payload?.title ?? ''}|${payload?.artist ?? ''}|${first}|${payload?.lines?.length ?? 0}`;
  }

  async function hideIfPlaybackStopped(at) {
    if (!renderer.isOpen) {
      pauseStartedAt = 0;
      return;
    }
    if (!pauseStartedAt) {
      pauseStartedAt = at;
      return;
    }
    if (at - pauseStartedAt >= hideDelayMs) {
      await renderer.close();
      pauseStartedAt = 0;
    }
  }

  async function tick() {
    if (pending || disposed) return;
    if (reopenAt && now() < reopenAt) return;
    pending = true;
    const receivedAt = now();
    try {
      const payload = await readLyrics();
      errorSince = 0;
      if (payload?.isPlaying) {
        pauseStartedAt = 0;
        // The user left through the glasses menu: do not steal the foreground back
        // while the same song keeps playing — but only for a bounded time, otherwise
        // one burst of host-side collapses silences the whole song.
        const key = songKey(payload);
        if (!wasPlaying || key !== lastSongKey) suppressUntil = 0;
        if (suppressUntil && receivedAt >= suppressUntil) suppressUntil = 0;
        lastSongKey = key;
        wasPlaying = true;
        const position = positionAt(payload, receivedAt, now());
        const view = buildView(normalizeLines(payload.lines), position);
        const suppressed = suppressUntil > 0;
        observe({ payload, view, position, suppressed, detached });
        if (suppressed) return;
        // 页面已经被宿主收掉：这个会话里建不回来，别再把失败的 create 刷进日志。
        if (detached && !renderer.isOpen) return;
        await renderer.update(view);
      } else {
        wasPlaying = false;
        const view = buildView(normalizeLines(payload?.lines), Number(payload?.positionMs ?? 0));
        observe({ payload, view, position: Number(payload?.positionMs ?? 0), suppressed: suppressUntil > 0, paused: true });
        await hideIfPlaybackStopped(receivedAt);
      }
    } catch (error) {
      // 读不到 ≠ 没在播。冻结、超时、进程被换出都会走到这里，先保住画面。
      const silentFor = errorSince ? receivedAt - errorSince : 0;
      if (!errorSince) errorSince = receivedAt;
      wasPlaying = false;
      observe({ error, stale: true, silentFor });
      if (silentFor >= BRIDGE_GRACE_MS) {
        errorSince = 0;
        pauseStartedAt = 0;
        await renderer.close();
      }
    } finally {
      pending = false;
    }
  }

  function onGlassesEvent() {
    // A tap / re-entry after an accidental page exit should repaint the same lines.
    suppressUntil = 0;
    reopenAt = 0;
    detached = false;
    renderer.reset();
    void tick();
  }

  /**
   * 眼镜侧「退到后台」(FOREGROUND_EXIT)：宿主把页面收掉了。实测同一会话里再也建
   * 不回来（所有形状都返回 1），所以这里只把状态改成「已收起」，不再每 2.5 秒去
   * 撞一次墙；等 sysEvent FOREGROUND_ENTER（重新进入插件 / Even App 重新加载插件）
   * 再立刻重画。
   */
  function onForegroundExit() {
    const at = now();
    const wasOpen = renderer.isOpen;
    renderer.markClosed();
    detached = true;
    reopenAt = 0;
    suppressUntil = 0;
    if (!wasOpen) return; // 页面本来就不在，别把计数当作用户操作
    recentExits = recentExits.filter((stamp) => at - stamp < EXIT_WINDOW_MS);
    recentExits.push(at);
  }

  /** 重新回到前台（sysEvent FOREGROUND_ENTER）：立刻重建并把当前这句画出去。 */
  function onForegroundEnter() {
    detached = false;
    suppressUntil = 0;
    reopenAt = 0;
    pauseStartedAt = 0;
    renderer.reset();
    void tick();
  }

  /** The OS took the page down (abnormal/system exit); pause briefly, then come back. */
  function suppressAutoShow() {
    suppressUntil = now() + SUPPRESS_MS;
    reopenAt = 0;
    detached = true;
    renderer.markClosed();
  }

  /**
   * 眼镜上双击：用户想退出。按 Even Hub 的约定，这里要请宿主弹系统确认框
   * （shutDownPageContainer(1)），确认后才收页；不能直接静默关掉。
   */
  async function requestExit() {
    const asked = await renderer.requestUserExit();
    if (asked) {
      // 确认框已经把决定权交给用户；在宿主真正收页之前不要再抢一次重绘。
      suppressUntil = now() + SUPPRESS_MS;
      reopenAt = 0;
    }
    return asked;
  }

  function dispose() {
    disposed = true;
  }

  return { tick, onGlassesEvent, onForegroundExit, onForegroundEnter, suppressAutoShow, requestExit, dispose };
}