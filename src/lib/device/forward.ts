import type { DeviceState, Modc } from "./model";
import { emptyModc } from "./modc";
import { masterOf, MODC_VOLUME } from "./master";

/**
 * Master of a Forge handed on to the next one in the RS485 chain (#30). A rotary encoder or remote at one
 * Forge changes only its own events; the MODC block "device sync" (type 3) sends up to four of them to the
 * slave port as event.block.N, which are the events 77+4N … 80+4N of the next Forge (firmware modc_device_sync,
 * cmd_event.c). The volume block there has to use these.
 */
const DEVICE_SYNC = 3;
const eventOf = (block: number, i: number) => 77 + 4 * block + i;

/** does the master of `a` reach `b`, the next Forge, without the GUI? */
export function forwarded(a: DeviceState, b: DeviceState): boolean {
  const from = masterOf(a), to = masterOf(b);
  if (!from || !to) return false;
  return Object.values(a.modc).some((m) => m.enable && m.type === DEVICE_SYNC && m.events.some((_, i) =>
    m.events[i] === from.odd && to.odd === eventOf((m.flags[0] & 3) + 1, i))
    && m.events.some((_, i) => m.events[i] === from.even && to.even === eventOf((m.flags[0] & 3) + 1, i)));
}

export interface ForwardPlan {
  /** events of `b` that get the present master of `a` before anything listens to them */
  events: number[];
  /** the volume block of `b` */
  volume: { n: number; block: Modc };
  /** the block "device sync" of `a` */
  sync: { n: number; block: Modc };
}

/** the blocks that hand the master of `a` on to `b`; null: `a` has none, or there is no free place */
export function planForward(a: DeviceState, b: DeviceState): ForwardPlan | null {
  const from = masterOf(a), to = masterOf(b);
  if (!from) return null;
  // the last block is the start and shutdown of the Forge
  const free = (s: DeviceState) => Array.from({ length: (s.identity.modcBlocks || 32) - 1 }, (_, i) => i + 1).find((n) => !s.modc[n] || s.modc[n].type === 0);
  const own = { ...b.modc, ...(to ? { [to.block]: emptyModc() } : {}) };
  const used = new Set(Object.values(own).flatMap((m) => m.events));
  const taken = new Set(Object.values(a.modc).filter((m) => m.type === DEVICE_SYNC).map((m) => (m.flags[0] & 3) + 1));
  const block = [1, 2, 3, 4].find((k) => !taken.has(k) && ![0, 1, 2, 3].some((i) => used.has(eventOf(k, i))));
  const nSync = free(a), nVol = to?.block ?? free(b);
  if (!block || !nSync || !nVol) return null;
  const old = to ? b.modc[to.block] : null, like = a.modc[from.block];
  const events = [eventOf(block, 0), eventOf(block, 1)];
  return {
    events,
    // an existing block keeps its outputs, correction and balance; a new one acts on the outputs of the first
    volume: { n: nVol, block: { enable: 1, type: MODC_VOLUME, flags: [...(old ?? like).flags], events: [...events, old?.events[2] ?? 0, old?.events[3] ?? 0],
      sets: old ? [...old.sets] : [0, 0, 0, 0] } },
    sync: { n: nSync, block: { ...emptyModc(), enable: 1, type: DEVICE_SYNC, flags: [block - 1, 0, 0, 0], events: [from.odd, from.even, 0, 0] } },
  };
}
