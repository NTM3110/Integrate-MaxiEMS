/* Local touchscreen shortcut for the Sway keyboard controller. */
#define _GNU_SOURCE
#include <signal.h>
#include <spawn.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include "wlr-layer-shell-client.h"

#define EDGE_HEIGHT 12
#define MIN_RISE 72
#define MAX_SWAY 52
#define REOPEN_DELAY_MS 100

static const char keyboard_command[] = "/usr/local/sbin/maxiems-keyboard";
extern char **environ;

struct session {
	struct wl_compositor *compositor;
	struct wl_shm *shm;
	struct zwlr_layer_shell_v1 *shell;
	struct wl_seat *seat;
	struct wl_touch *touch;
	struct wl_surface *surface;
	uint32_t seat_name, started, last_open;
	int32_t finger, start_x, start_y, x, y;
	unsigned contacts;
	bool tracking, opened, closed, failed, debug;
};

static void open_keyboard(struct session *s)
{
	pid_t child;
	/* The controller can show the existing wvkbd surface after its Hide button. */
	char *const args[] = { (char *)keyboard_command, "normal", NULL };
	int error = posix_spawn(&child, keyboard_command, NULL, NULL, args, environ);
	if (error != 0)
		fprintf(stderr, "Could not start keyboard command: %s\n", strerror(error));
	else if (s->debug)
		fprintf(stderr, "Swipe accepted. Started keyboard command.\n");
}

static void touch_down(void *data, struct wl_touch *touch, uint32_t serial,
		uint32_t time, struct wl_surface *surface, int32_t id, wl_fixed_t x, wl_fixed_t y)
{
	(void)touch;
	(void)serial;
	struct session *s = data;
	s->contacts++;
	s->tracking = s->contacts == 1 && surface == s->surface;
	if (s->tracking) {
		s->finger = id;
		s->started = time;
		s->start_x = s->x = wl_fixed_to_int(x);
		s->start_y = s->y = wl_fixed_to_int(y);
		if (s->debug)
			fprintf(stderr, "Touch began at strip coordinates %d,%d.\n", s->x, s->y);
	} else if (s->debug && s->contacts > 1) {
		fprintf(stderr, "Swipe canceled by additional contact.\n");
	}
}

static void touch_motion(void *data, struct wl_touch *touch, uint32_t time,
		int32_t id, wl_fixed_t x, wl_fixed_t y)
{
	(void)touch;
	(void)time;
	struct session *s = data;
	if (s->tracking && s->finger == id) {
		s->x = wl_fixed_to_int(x);
		s->y = wl_fixed_to_int(y);
		if (abs(s->x - s->start_x) > MAX_SWAY) {
			s->tracking = false;
			if (s->debug)
				fprintf(stderr, "Swipe canceled by horizontal travel over %d px.\n", MAX_SWAY);
		}
	}
}

static void touch_up(void *data, struct wl_touch *touch, uint32_t serial, uint32_t time, int32_t id)
{
	(void)touch;
	(void)serial;
	struct session *s = data;
	if (s->contacts > 0)
		s->contacts--;
	if (!s->tracking || s->finger != id)
		return;
	s->tracking = false;
	int32_t rise = s->start_y - s->y;
	uint32_t elapsed = time - s->started;
	bool rate_limited = s->opened && time - s->last_open < REOPEN_DELAY_MS;
	if (rise >= MIN_RISE && !rate_limited) {
		s->opened = true;
		s->last_open = time;
		if (s->debug)
			fprintf(stderr, "Swipe matched: upward travel %d px, duration %u ms.\n", rise, elapsed);
		open_keyboard(s);
	} else if (s->debug) {
		fprintf(stderr, "Swipe ignored: upward travel %d px (need %d), duration %u ms, rate limited %s.\n",
				rise, MIN_RISE, elapsed, rate_limited ? "yes" : "no");
	}
}

static void touch_cancel(void *data, struct wl_touch *touch)
{
	(void)touch;
	struct session *s = data;
	if (s->debug && s->tracking)
		fprintf(stderr, "Swipe canceled by compositor.\n");
	s->contacts = 0;
	s->tracking = false;
}

static void touch_frame(void *data, struct wl_touch *touch)
{
	(void)data;
	(void)touch;
}

static const struct wl_touch_listener touch_events = {
	.down = touch_down, .up = touch_up, .motion = touch_motion,
	.frame = touch_frame, .cancel = touch_cancel,
};

static void release_touch(struct session *s)
{
	if (!s->touch)
		return;
	touch_cancel(s, s->touch);
	if (wl_touch_get_version(s->touch) >= WL_TOUCH_RELEASE_SINCE_VERSION)
		wl_touch_release(s->touch);
	else
		wl_touch_destroy(s->touch);
	s->touch = NULL;
}

static void seat_capabilities(void *data, struct wl_seat *seat, uint32_t capabilities)
{
	struct session *s = data;
	if (s->debug)
		fprintf(stderr, "Seat touch capability: %s.\n",
				capabilities & WL_SEAT_CAPABILITY_TOUCH ? "available" : "unavailable");
	if (!(capabilities & WL_SEAT_CAPABILITY_TOUCH)) {
		release_touch(s);
	} else if (!s->touch) {
		s->touch = wl_seat_get_touch(seat);
		if (!s->touch) {
			s->failed = true;
			return;
		}
		wl_touch_add_listener(s->touch, &touch_events, s);
	}
}

static void seat_name(void *data, struct wl_seat *seat, const char *name)
{
	(void)data;
	(void)seat;
	(void)name;
}

static const struct wl_seat_listener seat_events = {
	.capabilities = seat_capabilities, .name = seat_name,
};

static void global(void *data, struct wl_registry *registry, uint32_t name,
		const char *interface, uint32_t version)
{
	struct session *s = data;
	if (!s->compositor && strcmp(interface, wl_compositor_interface.name) == 0)
		s->compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 1);
	else if (!s->shm && strcmp(interface, wl_shm_interface.name) == 0)
		s->shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
	else if (!s->shell && strcmp(interface, zwlr_layer_shell_v1_interface.name) == 0)
		s->shell = wl_registry_bind(registry, name, &zwlr_layer_shell_v1_interface, 1);
	else if (!s->seat && strcmp(interface, wl_seat_interface.name) == 0) {
		s->seat = wl_registry_bind(registry, name, &wl_seat_interface, version < 3 ? version : 3);
		if (s->seat) {
			s->seat_name = name;
			wl_seat_add_listener(s->seat, &seat_events, s);
		}
	}
}

static void global_remove(void *data, struct wl_registry *registry, uint32_t name)
{
	(void)registry;
	struct session *s = data;
	if (s->seat && name == s->seat_name) {
		release_touch(s);
		wl_seat_destroy(s->seat);
		s->seat = NULL;
	}
}

static const struct wl_registry_listener registry_events = {
	.global = global, .global_remove = global_remove,
};

static void configure(void *data, struct zwlr_layer_surface_v1 *layer,
		uint32_t serial, uint32_t width, uint32_t height)
{
	struct session *s = data;
	zwlr_layer_surface_v1_ack_configure(layer, serial);
	if (height == 0)
		height = EDGE_HEIGHT;
	if (width == 0 || (uint64_t)width * height > INT32_MAX / 4) {
		s->failed = true;
		return;
	}
	int32_t size = (int32_t)(width * height * 4);
	int fd = memfd_create("maxiems-keyboard-edge", MFD_CLOEXEC);
	if (fd < 0 || ftruncate(fd, (off_t)size) < 0) {
		perror("Could not allocate gesture surface");
		if (fd >= 0)
			close(fd);
		s->failed = true;
		return;
	}
	/* A new, zero-filled ARGB buffer makes the touch strip transparent. */
	struct wl_shm_pool *pool = wl_shm_create_pool(s->shm, fd, size);
	close(fd);
	if (!pool) {
		s->failed = true;
		return;
	}
	struct wl_buffer *buffer = wl_shm_pool_create_buffer(pool, 0, width, height,
			width * 4, WL_SHM_FORMAT_ARGB8888);
	wl_shm_pool_destroy(pool);
	if (!buffer) {
		s->failed = true;
		return;
	}
	wl_surface_attach(s->surface, buffer, 0, 0);
	wl_surface_damage(s->surface, 0, 0, width, height);
	wl_surface_commit(s->surface);
	wl_buffer_destroy(buffer);
	if (s->debug)
		fprintf(stderr, "Configured bottom touch strip %ux%u logical px.\n", width, height);
}

static void closed(void *data, struct zwlr_layer_surface_v1 *layer)
{
	(void)layer;
	struct session *s = data;
	s->closed = true;
}

static const struct zwlr_layer_surface_v1_listener layer_events = {
	.configure = configure, .closed = closed,
};

int main(int argc, char **argv)
{
	struct session s = {0};
	if (argc == 2 && strcmp(argv[1], "--debug") == 0) {
		s.debug = true;
	} else if (argc != 1) {
		fprintf(stderr, "Usage: %s [--debug]\n", argv[0]);
		return EXIT_FAILURE;
	}
	struct wl_display *display = wl_display_connect(NULL);
	if (!display) {
		fprintf(stderr, "Start the keyboard gesture helper inside a Sway session.\n");
		return EXIT_FAILURE;
	}
	/* Reap the local command automatically. It can wait independently of input. */
	signal(SIGCHLD, SIG_IGN);
	struct wl_registry *registry = wl_display_get_registry(display);
	wl_registry_add_listener(registry, &registry_events, &s);
	if (wl_display_roundtrip(display) < 0 || !s.compositor || !s.shm || !s.shell) {
		fprintf(stderr, "The compositor does not provide the Wayland globals required for the gesture strip.\n");
		wl_display_disconnect(display);
		return EXIT_FAILURE;
	}
	if (s.debug && !s.seat)
		fprintf(stderr, "Compositor has not announced a Wayland seat.\n");
	s.surface = wl_compositor_create_surface(s.compositor);
	if (!s.surface) {
		wl_display_disconnect(display);
		return EXIT_FAILURE;
	}
	/* Sway hit-tests overlay surfaces even when a window is fullscreen. */
	struct zwlr_layer_surface_v1 *layer = zwlr_layer_shell_v1_get_layer_surface(s.shell,
			s.surface, NULL, ZWLR_LAYER_SHELL_V1_LAYER_OVERLAY, "maxiems-keyboard-gesture");
	if (!layer) {
		wl_display_disconnect(display);
		return EXIT_FAILURE;
	}
	zwlr_layer_surface_v1_add_listener(layer, &layer_events, &s);
	zwlr_layer_surface_v1_set_anchor(layer, ZWLR_LAYER_SURFACE_V1_ANCHOR_BOTTOM
			| ZWLR_LAYER_SURFACE_V1_ANCHOR_LEFT | ZWLR_LAYER_SURFACE_V1_ANCHOR_RIGHT);
	zwlr_layer_surface_v1_set_size(layer, 0, EDGE_HEIGHT);
	zwlr_layer_surface_v1_set_exclusive_zone(layer, -1);
	zwlr_layer_surface_v1_set_keyboard_interactivity(layer, ZWLR_LAYER_SURFACE_V1_KEYBOARD_INTERACTIVITY_NONE);
	wl_surface_commit(s.surface);
	while (!s.closed && !s.failed && wl_display_dispatch(display) >= 0) {
	}
	wl_display_disconnect(display);
	return s.closed && !s.failed ? EXIT_SUCCESS : EXIT_FAILURE;
}
