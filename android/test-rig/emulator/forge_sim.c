/* The Forge firmware (forge-dsp-community/firmware, native build with -DSIM, see tools/sim there) as a process:
 * request lines on stdin, everything the Forge sends on stdout. SIGUSR1 = power cycle (the EEPROM stays).
 * A set system.boot restarts it as well. "@done" ends the answers of each request. */
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
uint8_t *sim_eeprom(void);
uint8_t *sim_at24(void);
int sim_boot(void);
void sim_command(const char *cmd);
void sim_loop(uint16_t ms);
const char *sim_output(void);
int sim_reset_pending(void);

static volatile sig_atomic_t cycle;
static void on_usr1(int s) { (void)s; cycle = 1; }
static void out(void) { const char *o = sim_output(); if (*o) { fputs(o, stdout); fflush(stdout); } }
static void boot(void) { sim_boot(); if (sim_reset_pending()) sim_boot(); out(); }
static long ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000 + t.tv_nsec / 1000000; }

int main(void)
{
	memset(sim_eeprom(), 0xFF, 4096);
	memset(sim_at24(), 0xFF, 65536);
	signal(SIGUSR1, on_usr1);
	boot();
	char buf[512]; size_t n = 0; long last = ms();
	for (;;) {
		struct pollfd p = { .fd = 0, .events = POLLIN };
		poll(&p, 1, 10);
		if (cycle) { cycle = 0; n = 0; boot(); }
		if (p.revents & (POLLIN | POLLHUP)) {
			char c[256]; ssize_t k = read(0, c, sizeof c);
			if (k == 0) return 0;
			for (ssize_t i = 0; i < k; i++) {
				if (c[i] == '\r' || c[i] == '\n') {
					buf[n] = 0;
					if (n) { sim_command(buf); out(); puts("@done"); fflush(stdout); if (sim_reset_pending()) boot(); }
					n = 0;
				} else if (n < sizeof buf - 1) buf[n++] = c[i];
			}
		}
		long now = ms();
		if (now > last) { sim_loop((uint16_t)(now - last)); last = now; out(); }
	}
}
