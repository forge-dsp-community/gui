import type { Transport } from "./types";

/**
 * Two transports as an RS485 chain, the second behind the slave port of the first (firmware
 * cmd_route.c): a request for device n > 1 goes on with n - 1, and every line of the second comes
 * back with its number + 1. For the simulator and the tests (#30).
 */
export function chainTransport(first: Transport, next: Transport): Transport {
  const down = /^(\s*\w+\.)([2-6])(?= )/, up = /^(\s*[<>*!#]\.)([1-5])(?= )/;
  return {
    name: `${first.name} + ${next.name}`,
    async write(text) {
      for (const line of text.split(/\r?\n/)) {
        if (!line.trim()) continue;
        if (down.test(line)) await next.write(line.replace(down, (_, a, n) => a + (Number(n) - 1)) + "\r\n");
        else await first.write(line + "\r\n");
      }
    },
    onLine(fn) {
      first.onLine(fn);
      next.onLine((l) => fn(l.replace(up, (_, a, n) => a + (Number(n) + 1))));
    },
    async close() { await Promise.all([first.close(), next.close()]); },
  };
}
