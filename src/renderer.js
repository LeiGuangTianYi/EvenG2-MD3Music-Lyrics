import { clampLine } from './core.js';

/** Brightness range on the G2 is 0..4 and the panels are monochrome. */
export const BRIGHT = 4;
export const DIM = 2;

/** 三行布局，画布 576×288。 */
export const LAYOUT = [
  { key: 'previous', id: 1, name: 'previous-line', x: 24, y: 52, width: 528, height: 44, color: DIM },
  { key: 'current', id: 2, name: 'current-line', x: 24, y: 118, width: 528, height: 60, color: BRIGHT },
  { key: 'next', id: 3, name: 'next-line', x: 24, y: 184, width: 528, height: 44, color: DIM },
];

/** 单容器兜底：整屏一行，只保证「歌词能看见」。 */
const FULL_SCREEN = [{ key: 'current', id: 1, name: 'current-line', x: 0, y: 0, width: 576, height: 288, color: BRIGHT }];

/** 单容器兜底：居中一行。 */
const ONE_ROW = [{ key: 'current', id: 1, name: 'current-line', x: 24, y: 118, width: 528, height: 60, color: BRIGHT }];

/**
 * 心跳：播放中即使歌词没变，也每 5 秒把当前句重写一次。
 * 两次作用：① 让宿主的眼镜页不会因为「长时间没有 BLE 写入」被回收；
 * ② 这次重写本身就是一次探活 —— 页面被宿主悄悄关掉时，写入会返回非 0，
 *    我们据此立刻重建，而不是一直往一个不存在的容器里写。
 */
const KEEPALIVE_MS = 5000;

/** 重建页面之间的最小间隔，避免在宿主抽风时反复开关页。 */
const RECOVER_GAP_MS = 6000;

function buildText(row, content, extra) {
  const base = {
    xPosition: row.x,
    yPosition: row.y,
    width: row.width,
    height: row.height,
    containerID: row.id,
    containerName: row.name,
    content,
    isEventCapture: row.key === 'current' ? 1 : 0,
  };
  return { ...base, ...extra };
}

const withBorder = (extra) => ({ borderWidth: 0, borderColor: 15, borderRadius: 0, paddingLength: 8, ...extra });
const noExtras = {};

/**
 * Even App 2.4.0 的宿主校验比 SDK 自身严格：容器字段组合不对就返回
 * StartUpPageCreateResult.invalid(1)。不同版本的宿主接受的形状不一样，所以这里
 * 逐个候选去试，第一个被接受的形状即锁定并复用；全部失败时页面日志里能看到
 * 每一种候选的返回码。
 */
export const CANDIDATES = [
  {
    name: 'rows3+border',
    rows: LAYOUT,
    extra: () => withBorder(),
    color: false,
  },
  {
    name: 'rows3+border+z+color',
    rows: LAYOUT,
    extra: (row) => withBorder({ zOrderIndex: row.id, textColor: row.color }),
    color: true,
  },
  {
    name: 'rows3+plain',
    rows: LAYOUT,
    extra: () => noExtras,
    color: false,
  },
  {
    name: 'single-full',
    rows: FULL_SCREEN,
    extra: () => withBorder({ textColor: BRIGHT }),
    color: true,
  },
  {
    name: 'single-row',
    rows: ONE_ROW,
    extra: () => withBorder({ textColor: BRIGHT }),
    color: true,
  },
];

function payloadFor(candidate, view) {
  return {
    containerTotalNum: candidate.rows.length,
    textObject: candidate.rows.map((row) =>
      buildText(row, clampLine(view[row.key]), candidate.extra(row)),
    ),
  };
}

/** 兼容旧测试/外部调用：默认形状的页面对象。 */
export function pageObject(view) {
  return payloadFor(CANDIDATES[0], view);
}

function isOk(result) {
  if (result === undefined || result === null) return true; // 老宿主不返回值
  if (result === true || result === 0) return true;
  if (typeof result === 'string') {
    const text = result.toLowerCase();
    return text === 'success' || text === 'ok' || text === '0';
  }
  if (typeof result === 'object') {
    const code = result.code ?? result.result ?? result.status;
    return code === undefined || code === 0;
  }
  return false;
}

/**
 * Owns the glasses page: negotiates a page shape the host accepts, creates it on
 * demand, patches only the rows that changed (each patch is a Bluetooth round trip),
 * and keeps itself alive.
 *
 * 断连的根因不是「蓝牙断了」，而是宿主可以在不通知我们的情况下把页面收掉
 * （闲置回收、前台切换、系统清理）。以前我们只在 pageOpen=false 时才重建，
 * 而 pageOpen 只是我们自己的记忆，于是会出现「App 里一切正常、眼镜一片空白」。
 * 现在每一次写入都是探活：写入被拒就认为页面已经不在，走一次强制重建。
 */
export function createRenderer(bridge, { logger = console, now = Date.now } = {}) {
  let pageOpen = false;
  let active = null; // the CANDIDATES entry the host accepted
  let nextRetryAt = 0;
  let lastResetAt = -Infinity;
  let lastPaintAt = now();
  let failStreak = 0;
  const shown = { previous: undefined, current: undefined, next: undefined };

  function activeRows() {
    return active?.rows ?? LAYOUT;
  }

  function forgetShown() {
    for (const row of activeRows()) shown[row.key] = undefined;
  }

  async function attempt(candidate, view) {
    let result;
    try {
      result = await bridge.createStartUpPageContainer(payloadFor(candidate, view));
    } catch (error) {
      logger.warn?.(`[g2-lyrics] shape ${candidate.name} threw ${error?.message ?? error}`);
      return false;
    }
    logger.info?.(`[g2-lyrics] shape ${candidate.name} -> ${result}`);
    if (isOk(result)) return true;
    logger.warn?.(`[g2-lyrics] shape ${candidate.name} rejected ${result}`);
    // 刻意不在这里 shutDownPageContainer：宿主对「已存在的页面」重创建也会回
    // invalid，盲目关页会把正在正常显示的那一页一起清掉。强制关页只在
    // openPage 里所有候选都被拒之后做一次。
    return false;
  }

  /** 强制关闭宿主侧可能残留的僵尸页，然后重新协商形状。 */
  async function hardReset(reason) {
    if (now() - lastResetAt < RECOVER_GAP_MS) return false;
    lastResetAt = now();
    pageOpen = false;
    failStreak = 0;
    forgetShown();
    logger.info?.(`[g2-lyrics] hard reset (${reason})`);
    try {
      await bridge.shutDownPageContainer(1); // 1 = 强制关闭
    } catch (error) {
      logger.warn?.('[g2-lyrics] force shutdown failed', error);
    }
    nextRetryAt = 0;
    return true;
  }

  async function openPage(view) {
    if (now() < nextRetryAt) return false;
    const order = active ? [active, ...CANDIDATES.filter((c) => c !== active)] : CANDIDATES;
    for (const candidate of order) {
      if (await attempt(candidate, view)) {
        active = candidate;
        pageOpen = true;
        failStreak = 0;
        // 不调用 markShown：让第一次 update 把三行都重新刷一遍，并带上各自的
        // 亮度（当前句 4、上下句 2）。创建时可选的 textColor 在部分宿主上会被忽略，
        // 升级阶段再明确给一次最稳。
        logger.info?.(`[g2-lyrics] page opened with ${candidate.name}`);
        return true;
      }
    }

    // 所有形状都被拒：最常见的原因是宿主持有一张我们看不见的旧页面。
    // 强制关一次，再试一整轮；这一轮也失败就退避重试，绝不无限刷。
    if (await hardReset('all shapes rejected')) {
      for (const candidate of order) {
        if (await attempt(candidate, view)) {
          active = candidate;
          pageOpen = true;
          logger.info?.(`[g2-lyrics] page reopened after reset with ${candidate.name}`);
          return true;
        }
      }
    }
    nextRetryAt = now() + 1500;
    return false;
  }

  function writeRow(row, text) {
    return bridge.textContainerUpgrade({
      containerID: row.id,
      containerName: row.name,
      contentOffset: 0,
      contentLength: text.length,
      content: text,
      textColor: row.color,
    });
  }

  async function update(view) {
    if (!pageOpen && !(await openPage(view))) return false;

    const writes = []; // { row, text }
    for (const row of activeRows()) {
      const text = clampLine(view[row.key]);
      if (shown[row.key] === text) continue;
      writes.push({ row, text });
    }

    // 没有新句子时也要定期打一发心跳（探活 + 预热页面）。
    if (!writes.length && now() - lastPaintAt >= KEEPALIVE_MS) {
      const row = activeRows().find((item) => item.key === 'current') ?? activeRows()[0];
      writes.push({ row, text: clampLine(view[row.key]) });
    }
    if (!writes.length) return true;

    let results;
    try {
      results = await Promise.all(writes.map(({ row, text }) => writeRow(row, text).catch((error) => error)));
    } catch (error) {
      results = writes.map(() => error);
    }

    let refused = 0;
    results.forEach((result, index) => {
      if (isOk(result)) {
        shown[writes[index].row.key] = writes[index].text;
      } else {
        refused += 1;
      }
    });

    if (!refused) {
      failStreak = 0;
      lastPaintAt = now();
      return true;
    }

    failStreak += 1;
    logger.warn?.(`[g2-lyrics] ${refused}/${writes.length} writes refused`);
    // 一次失败可能只是蓝牙拥塞；连续两次说明页面真的不在了。
    if (failStreak >= 2) await hardReset('writes refused');
    return false;
  }

  /**
   * 用户在眼镜上双击 = 主动退出。这里必须用 exitMode 1：交给宿主弹系统确认框，
   * 用户点「确认」后宿主自己收页（随后会发 FOREGROUND_EXIT）。
   * exitMode 0 只用于「已经确认过」或「我们自己要静默收页」的清理，不能拿来响应用户操作。
   */
  async function requestUserExit() {
    if (!pageOpen) return false;
    logger.info?.('[g2-lyrics] user exit requested -> system confirm dialog');
    try {
      await bridge.shutDownPageContainer(1);
    } catch (error) {
      logger.warn?.('[g2-lyrics] exit confirmation failed', error);
      return false;
    }
    return true;
  }

  async function close() {
    if (!pageOpen) return false;
    pageOpen = false;
    forgetShown();
    failStreak = 0;
    try {
      await bridge.shutDownPageContainer(0);
    } catch (error) {
      logger.warn?.('[g2-lyrics] shutdown failed', error);
    }
    return true;
  }

  return {
    update,
    close,
    requestUserExit,
    reset() {
      forgetShown();
      lastPaintAt = 0; // 下一帧立刻整屏重绘
    },
    /** The OS tore the page down behind our back (user left via the glasses menu). */
    markClosed() {
      pageOpen = false;
      forgetShown();
      failStreak = 0;
    },
    get isOpen() {
      return pageOpen;
    },
    get shapeName() {
      return active?.name ?? 'none';
    },
  };
}