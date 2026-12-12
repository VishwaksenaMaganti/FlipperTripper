#include <furi.h>
#include <furi_hal.h>
#include <furi_hal_bt.h>
#include <gui/gui.h>
#include <input/input.h>
#include <notification/notification_messages.h>
#include <bt/bt_service/bt.h>
#include <profiles/serial_profile.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>

#define BT_SERIAL_BUF_SIZE 256
#define RX_STREAM_SIZE     1024
#define LINE_MAX_LEN       256
#define MAX_MAP_PTS        28

typedef enum {
    TurnStraight = 0,
    TurnLeft,
    TurnRight,
    TurnSlightLeft,
    TurnSlightRight,
    TurnUTurn,
    TurnRoundabout,
    TurnArrive,
} TurnType;

typedef enum {
    ViewModeHud = 0,
    ViewModeMap,
} ViewMode;

typedef enum {
    BacklightAuto = 0, // ON at night (18:00-06:00), OFF during day (06:00-18:00)
    BacklightOn,
    BacklightOff,
} BacklightMode;

typedef struct {
    int16_t x;
    int16_t y;
} MapPoint;

typedef struct {
    Gui* gui;
    ViewPort* view_port;
    NotificationApp* notifications;
    Bt* bt;
    FuriHalBleProfileBase* ble_profile;

    FuriMessageQueue* input_queue;
    FuriStreamBuffer* rx_stream;
    FuriMutex* mutex;

    char line_buf[LINE_MAX_LEN];
    size_t line_pos;

    // Navigation state from phone
    bool bt_connected;
    volatile bool need_reclaim;
    volatile bool need_advertise;
    volatile bool bt_state_changed;
    bool has_nav_data;
    TurnType turn;
    char dist_str[12];
    char eta_str[12];
    char speed_str[8];
    char instr_line1[22];
    char instr_line2[22];
    char full_instr[96];
    char then_str[64];
    char then_dist_str[12];
    char rem_dist_str[12];
    char last_instr[44];
    uint32_t scroll_step;

    // Live 2D route map points (pre-projected by phone to 128x64 layout)
    MapPoint map_pts[MAX_MAP_PTS];
    uint8_t map_pt_count;
    int16_t user_x;
    int16_t user_y;
    int16_t head_x;
    int16_t head_y;
    bool has_map_data;

    ViewMode view_mode;
    bool portrait_mode;
    bool vibro_enabled;
    BacklightMode backlight_mode;
    bool backlight_is_on;
    bool backlight_initialized;
    bool running;
} FlipperNavBleApp;

/* ---------- Helpers ---------- */

static char* next_field(char** cursor, char delim) {
    if(!*cursor) return "";
    char* start = *cursor;
    char* sep = strchr(start, delim);
    if(sep) {
        *sep = '\0';
        *cursor = sep + 1;
    } else {
        *cursor = NULL;
    }
    return start;
}

static TurnType parse_turn(const char* code) {
    if(strcmp(code, "L") == 0) return TurnLeft;
    if(strcmp(code, "R") == 0) return TurnRight;
    if(strcmp(code, "SL") == 0) return TurnSlightLeft;
    if(strcmp(code, "SR") == 0) return TurnSlightRight;
    if(strcmp(code, "U") == 0) return TurnUTurn;
    if(strcmp(code, "RB") == 0) return TurnRoundabout;
    if(strcmp(code, "F") == 0) return TurnArrive;
    return TurnStraight;
}

static bool is_night_time(void) {
    DateTime dt;
    furi_hal_rtc_get_datetime(&dt);
    return (dt.hour >= 18 || dt.hour < 6);
}

static void update_backlight(FlipperNavBleApp* app) {
    bool want_on = false;
    if(app->backlight_mode == BacklightAuto) {
        want_on = is_night_time();
    } else {
        want_on = (app->backlight_mode == BacklightOn);
    }

    if(!app->backlight_initialized || want_on != app->backlight_is_on) {
        if(want_on) {
            notification_message(app->notifications, &sequence_display_backlight_enforce_on);
        } else {
            notification_message(app->notifications, &sequence_display_backlight_enforce_auto);
            notification_message(app->notifications, &sequence_display_backlight_off);
        }
        app->backlight_is_on = want_on;
        app->backlight_initialized = true;
    }
}
static int16_t clamp_i16(int16_t v, int16_t lo, int16_t hi) {
    if(v < lo) return lo;
    if(v > hi) return hi;
    return v;
}

static void split_instruction_lines(FlipperNavBleApp* app, const char* text) {
    size_t len = strlen(text);
    if(len <= 16) {
        snprintf(app->instr_line1, sizeof(app->instr_line1), "%.16s", text);
        app->instr_line2[0] = '\0';
        return;
    }

    // Wrap cleanly at a space if possible
    size_t split = 16;
    for(size_t i = 16; i > 6; i--) {
        if(text[i] == ' ') {
            split = i;
            break;
        }
    }

    size_t copy1 = (split < sizeof(app->instr_line1) - 1) ? split : (sizeof(app->instr_line1) - 1);
    memcpy(app->instr_line1, text, copy1);
    app->instr_line1[copy1] = '\0';

    const char* rest = text + split;
    while(*rest == ' ') rest++;
    snprintf(app->instr_line2, sizeof(app->instr_line2), "%.16s", rest);
}

/* ---------- BLE Protocol Parser ----------
 * Turn packet: N|CODE|DIST|ETA|SPEED|INSTRUCTION[|THEN_TEXT|THEN_DIST|REM_DIST]
 *   Example:   N|R|250m|18m|42|Nandi Foothill|THEN KEEP L|1.4KM|14.2KM
 * Map packet:  M|ux,uy,hx,hy|x0,y0;x1,y1;...
 */

static void parse_packet(FlipperNavBleApp* app, char* line) {
    if(line[0] == 'N' && line[1] == '|') {
        char* cur = line + 2;
        const char* code = next_field(&cur, '|');
        const char* dist = next_field(&cur, '|');
        const char* eta = next_field(&cur, '|');
        const char* spd = next_field(&cur, '|');
        const char* instr = next_field(&cur, '|');
        const char* then_txt = next_field(&cur, '|');
        const char* then_dist = next_field(&cur, '|');
        const char* rem_dist = next_field(&cur, '|');

        char prev_instr[96];
        char prev_then[64];
        snprintf(prev_instr, sizeof(prev_instr), "%s", app->full_instr);
        snprintf(prev_then, sizeof(prev_then), "%s", app->then_str);

        app->turn = parse_turn(code);
        snprintf(app->dist_str, sizeof(app->dist_str), "%.10s", dist);
        snprintf(app->eta_str, sizeof(app->eta_str), "%.10s", eta);
        snprintf(app->speed_str, sizeof(app->speed_str), "%.5s", spd);
        snprintf(app->full_instr, sizeof(app->full_instr), "%.*s", (int)(sizeof(app->full_instr) - 1), instr);
        split_instruction_lines(app, instr);
        snprintf(app->then_str, sizeof(app->then_str), "%.*s", (int)(sizeof(app->then_str) - 1), then_txt);
        snprintf(app->then_dist_str, sizeof(app->then_dist_str), "%.10s", then_dist);
        snprintf(app->rem_dist_str, sizeof(app->rem_dist_str), "%.10s", rem_dist);

        if(strcmp(prev_instr, app->full_instr) != 0 || strcmp(prev_then, app->then_str) != 0) {
            app->scroll_step = 0;
        }

        if(app->vibro_enabled && strcmp(app->last_instr, instr) != 0) {
            notification_message(app->notifications, &sequence_single_vibro);
            snprintf(app->last_instr, sizeof(app->last_instr), "%.42s", instr);
        }

        update_backlight(app);
        app->has_nav_data = true;

    } else if(line[0] == 'M' && line[1] == '|') {
        char* cur = line + 2;
        char* user_part = next_field(&cur, '|');
        char* pts_part = next_field(&cur, '|');

        char* uc = user_part;
        app->user_x = clamp_i16((int16_t)strtol(next_field(&uc, ','), NULL, 10), 2, 125);
        app->user_y = clamp_i16((int16_t)strtol(next_field(&uc, ','), NULL, 10), 12, 51);
        app->head_x = clamp_i16((int16_t)strtol(next_field(&uc, ','), NULL, 10), 2, 125);
        app->head_y = clamp_i16((int16_t)strtol(next_field(&uc, ','), NULL, 10), 12, 51);

        app->map_pt_count = 0;
        char* pc = pts_part;
        while(pc && *pc && app->map_pt_count < MAX_MAP_PTS) {
            char* pair = next_field(&pc, ';');
            char* comma = strchr(pair, ',');
            if(comma) {
                *comma = '\0';
                int16_t px = clamp_i16((int16_t)strtol(pair, NULL, 10), 2, 125);
                int16_t py = clamp_i16((int16_t)strtol(comma + 1, NULL, 10), 12, 51);
                app->map_pts[app->map_pt_count].x = px;
                app->map_pts[app->map_pt_count].y = py;
                app->map_pt_count++;
            }
        }
        app->has_map_data = (app->map_pt_count >= 2);
    }
}

/* ---------- BLE Callbacks ---------- */

static uint16_t bt_serial_callback(SerialServiceEvent event, void* ctx) {
    FlipperNavBleApp* app = ctx;
    if(event.event == SerialServiceEventTypeDataReceived && event.data.size > 0) {
        furi_stream_buffer_send(app->rx_stream, event.data.buffer, event.data.size, 0);
    }
    return 0;
}

static void bt_status_callback(BtStatus status, void* ctx) {
    FlipperNavBleApp* app = ctx;
    if(status == BtStatusConnected) {
        app->bt_connected = true;
        app->need_reclaim = true;
    } else {
        app->bt_connected = false;
        if(status == BtStatusOff || status == BtStatusUnavailable) {
            app->need_advertise = true;
        }
    }
    app->bt_state_changed = true;
}

/* ---------- UI Rendering ---------- */

static void draw_turn_arrow_at(Canvas* canvas, TurnType turn, int16_t ox, int16_t oy) {
    switch(turn) {
    case TurnStraight:
        canvas_draw_box(canvas, ox + 18, oy + 22, 5, 24);
        canvas_draw_line(canvas, ox + 20, oy + 14, ox + 11, oy + 24);
        canvas_draw_line(canvas, ox + 20, oy + 15, ox + 11, oy + 25);
        canvas_draw_line(canvas, ox + 20, oy + 14, ox + 29, oy + 24);
        canvas_draw_line(canvas, ox + 20, oy + 15, ox + 29, oy + 25);
        break;
    case TurnLeft:
        canvas_draw_box(canvas, ox + 22, oy + 24, 5, 22);
        canvas_draw_box(canvas, ox + 12, oy + 24, 15, 5);
        canvas_draw_line(canvas, ox + 7, oy + 26, ox + 15, oy + 18);
        canvas_draw_line(canvas, ox + 8, oy + 26, ox + 16, oy + 18);
        canvas_draw_line(canvas, ox + 7, oy + 26, ox + 15, oy + 34);
        canvas_draw_line(canvas, ox + 8, oy + 26, ox + 16, oy + 34);
        break;
    case TurnRight:
        canvas_draw_box(canvas, ox + 12, oy + 24, 5, 22);
        canvas_draw_box(canvas, ox + 12, oy + 24, 15, 5);
        canvas_draw_line(canvas, ox + 33, oy + 26, ox + 25, oy + 18);
        canvas_draw_line(canvas, ox + 32, oy + 26, ox + 24, oy + 18);
        canvas_draw_line(canvas, ox + 33, oy + 26, ox + 25, oy + 34);
        canvas_draw_line(canvas, ox + 32, oy + 26, ox + 24, oy + 34);
        break;
    case TurnSlightLeft:
        canvas_draw_box(canvas, ox + 22, oy + 30, 5, 16);
        canvas_draw_line(canvas, ox + 24, oy + 30, ox + 13, oy + 18);
        canvas_draw_line(canvas, ox + 25, oy + 30, ox + 14, oy + 18);
        canvas_draw_line(canvas, ox + 13, oy + 18, ox + 21, oy + 18);
        canvas_draw_line(canvas, ox + 13, oy + 18, ox + 13, oy + 26);
        break;
    case TurnSlightRight:
        canvas_draw_box(canvas, ox + 14, oy + 30, 5, 16);
        canvas_draw_line(canvas, ox + 16, oy + 30, ox + 27, oy + 18);
        canvas_draw_line(canvas, ox + 15, oy + 30, ox + 26, oy + 18);
        canvas_draw_line(canvas, ox + 27, oy + 18, ox + 19, oy + 18);
        canvas_draw_line(canvas, ox + 27, oy + 18, ox + 27, oy + 26);
        break;
    case TurnUTurn:
        canvas_draw_box(canvas, ox + 24, oy + 20, 4, 26);
        canvas_draw_box(canvas, ox + 12, oy + 18, 16, 4);
        canvas_draw_box(canvas, ox + 12, oy + 18, 4, 16);
        canvas_draw_line(canvas, ox + 14, oy + 38, ox + 8, oy + 31);
        canvas_draw_line(canvas, ox + 14, oy + 38, ox + 20, oy + 31);
        break;
    case TurnRoundabout:
        canvas_draw_circle(canvas, ox + 20, oy + 28, 7);
        canvas_draw_circle(canvas, ox + 20, oy + 28, 6);
        canvas_draw_box(canvas, ox + 19, oy + 35, 3, 11);
        canvas_draw_line(canvas, ox + 20, oy + 14, ox + 20, oy + 21);
        canvas_draw_line(canvas, ox + 20, oy + 14, ox + 15, oy + 19);
        canvas_draw_line(canvas, ox + 20, oy + 14, ox + 25, oy + 19);
        break;
    case TurnArrive:
        canvas_draw_box(canvas, ox + 12, oy + 15, 3, 31);
        canvas_draw_frame(canvas, ox + 15, oy + 15, 16, 12);
        canvas_draw_box(canvas, ox + 15, oy + 15, 4, 4);
        canvas_draw_box(canvas, ox + 23, oy + 15, 4, 4);
        canvas_draw_box(canvas, ox + 19, oy + 19, 4, 4);
        canvas_draw_box(canvas, ox + 27, oy + 19, 4, 4);
        canvas_draw_box(canvas, ox + 15, oy + 23, 4, 4);
        canvas_draw_box(canvas, ox + 23, oy + 23, 4, 4);
        break;
    }
}

static void render_waiting(Canvas* canvas, FlipperNavBleApp* app) {
    if(app->portrait_mode) {
        canvas_set_font(canvas, FontPrimary);
        canvas_draw_str_aligned(canvas, 32, 16, AlignCenter, AlignBottom, "Flipper");
        canvas_draw_str_aligned(canvas, 32, 28, AlignCenter, AlignBottom, "Nav BLE");
        canvas_draw_line(canvas, 4, 32, 59, 32);

        canvas_set_font(canvas, FontSecondary);
        if(app->bt_connected) {
            canvas_draw_str_aligned(canvas, 32, 52, AlignCenter, AlignBottom, "Connected!");
            canvas_draw_str_aligned(canvas, 32, 66, AlignCenter, AlignBottom, "Start route");
            canvas_draw_str_aligned(canvas, 32, 77, AlignCenter, AlignBottom, "on phone");
        } else {
            canvas_draw_str_aligned(canvas, 32, 52, AlignCenter, AlignBottom, "Waiting for");
            canvas_draw_str_aligned(canvas, 32, 64, AlignCenter, AlignBottom, "Phone...");
        }
        canvas_draw_str_aligned(canvas, 32, 112, AlignCenter, AlignBottom, "L/R: Rotate");
        canvas_draw_str_aligned(canvas, 32, 124, AlignCenter, AlignBottom, "BACK: Exit");
        return;
    }

    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str_aligned(canvas, 64, 14, AlignCenter, AlignBottom, "Flipper Nav BLE");
    canvas_draw_line(canvas, 8, 17, 120, 17);

    canvas_set_font(canvas, FontSecondary);
    if(app->bt_connected) {
        canvas_draw_str_aligned(canvas, 64, 32, AlignCenter, AlignBottom, "Phone Connected!");
        canvas_draw_str_aligned(canvas, 64, 44, AlignCenter, AlignBottom, "Start route on phone");
    } else {
        canvas_draw_str_aligned(canvas, 64, 32, AlignCenter, AlignBottom, "Waiting for Phone...");
        canvas_draw_str_aligned(canvas, 64, 44, AlignCenter, AlignBottom, "Open Companion App");
    }
    canvas_draw_str_aligned(canvas, 64, 61, AlignCenter, AlignBottom, "L/R:Rotate  BACK:Exit");
}

static void draw_mini_turn_colored(Canvas* canvas, TurnType turn, int16_t x, int16_t y, Color color) {
    canvas_set_color(canvas, color);
    switch(turn) {
    case TurnStraight:
        canvas_draw_line(canvas, x + 4, y + 8, x + 4, y + 1);
        canvas_draw_line(canvas, x + 4, y + 1, x + 1, y + 4);
        canvas_draw_line(canvas, x + 4, y + 1, x + 7, y + 4);
        break;
    case TurnLeft:
    case TurnSlightLeft:
        canvas_draw_line(canvas, x + 6, y + 8, x + 6, y + 4);
        canvas_draw_line(canvas, x + 6, y + 4, x + 1, y + 4);
        canvas_draw_line(canvas, x + 1, y + 4, x + 3, y + 2);
        canvas_draw_line(canvas, x + 1, y + 4, x + 3, y + 6);
        break;
    case TurnRight:
    case TurnSlightRight:
        canvas_draw_line(canvas, x + 2, y + 8, x + 2, y + 4);
        canvas_draw_line(canvas, x + 2, y + 4, x + 7, y + 4);
        canvas_draw_line(canvas, x + 7, y + 4, x + 5, y + 2);
        canvas_draw_line(canvas, x + 7, y + 4, x + 5, y + 6);
        break;
    case TurnUTurn:
        canvas_draw_line(canvas, x + 6, y + 8, x + 6, y + 2);
        canvas_draw_line(canvas, x + 6, y + 2, x + 2, y + 2);
        canvas_draw_line(canvas, x + 2, y + 2, x + 2, y + 7);
        break;
    case TurnRoundabout:
        canvas_draw_circle(canvas, x + 4, y + 4, 3);
        canvas_draw_line(canvas, x + 4, y + 7, x + 4, y + 9);
        break;
    case TurnArrive:
        canvas_draw_line(canvas, x + 2, y + 1, x + 2, y + 8);
        canvas_draw_box(canvas, x + 2, y + 1, 5, 4);
        break;
    }
    canvas_set_color(canvas, ColorBlack);
}

static void get_rtc_time_str(char* buf, size_t len) {
    DateTime dt;
    furi_hal_rtc_get_datetime(&dt);
    snprintf(buf, len, "%02u:%02u", dt.hour, dt.minute);
}

static void draw_rolling_text(
    Canvas* canvas,
    int32_t x,
    int32_t y,
    size_t max_width,
    const char* text,
    uint32_t scroll_step,
    bool center_if_fits) {
    if(!text || !text[0] || max_width == 0) return;

    if(canvas_string_width(canvas, text) <= max_width) {
        if(center_if_fits) {
            canvas_draw_str_aligned(
                canvas, x + (int32_t)(max_width / 2), y, AlignCenter, AlignBottom, text);
        } else {
            canvas_draw_str(canvas, x, y, text);
        }
        return;
    }

    size_t len = strlen(text);
    if(len > 94) len = 94;
    const char* gap = "   ";
    const size_t gap_len = 3;
    size_t period = len + gap_len;

    char loop_buf[200];
    memcpy(loop_buf, text, len);
    memcpy(loop_buf + len, gap, gap_len);
    memcpy(loop_buf + period, text, len);
    loop_buf[period + len] = '\0';

    const uint32_t pause_ticks = 4;
    uint32_t cycle = (uint32_t)period + pause_ticks;
    uint32_t tick = scroll_step % cycle;
    size_t offset = (tick < pause_ticks) ? 0 : (size_t)(tick - pause_ticks);

    char slice[96];
    const char* start = loop_buf + offset;
    size_t avail = strlen(start);
    if(avail >= sizeof(slice)) avail = sizeof(slice) - 1;
    memcpy(slice, start, avail);
    slice[avail] = '\0';

    while(avail > 1 && canvas_string_width(canvas, slice) > max_width) {
        avail--;
        slice[avail] = '\0';
    }
    canvas_draw_str(canvas, x, y, slice);
}

static void render_hud(Canvas* canvas, FlipperNavBleApp* app) {
    char clock_str[8];
    get_rtc_time_str(clock_str, sizeof(clock_str));
    const char* dir_full = app->full_instr[0] ? app->full_instr : "FOLLOW ROUTE";

    if(app->portrait_mode) {
        // Top Google Maps maneuver card (2, 2, 60, 56)
        canvas_set_color(canvas, ColorBlack);
        canvas_draw_rbox(canvas, 2, 2, 60, 56, 1);
        canvas_set_color(canvas, ColorWhite);
        draw_turn_arrow_at(canvas, app->turn, 12, -11);

        canvas_set_font(canvas, FontPrimary);
        canvas_draw_str_aligned(
            canvas, 32, 43, AlignCenter, AlignBottom, app->dist_str[0] ? app->dist_str : "--");

        canvas_set_font(canvas, FontSecondary);
        uint16_t l1_w = app->instr_line1[0] ? canvas_string_width(canvas, app->instr_line1) : 0;
        uint16_t l2_w = app->instr_line2[0] ? canvas_string_width(canvas, app->instr_line2) : 0;
        size_t split_cov =
            strlen(app->instr_line1) + (app->instr_line2[0] ? (1 + strlen(app->instr_line2)) : 0);
        bool fits_two_lines =
            (l1_w <= 54) && (!app->instr_line2[0] || l2_w <= 58) &&
            (strlen(dir_full) <= split_cov + 1);

        if(fits_two_lines && app->instr_line2[0]) {
            canvas_draw_str_aligned(canvas, 32, 55, AlignCenter, AlignBottom, app->instr_line1);
            canvas_set_color(canvas, ColorBlack);
            canvas_draw_str_aligned(canvas, 32, 70, AlignCenter, AlignBottom, app->instr_line2);
        } else {
            draw_rolling_text(canvas, 5, 55, 54, dir_full, app->scroll_step, true);
            canvas_set_color(canvas, ColorBlack);
            char spd_line[20];
            snprintf(
                spd_line,
                sizeof(spd_line),
                "%s %sKM/H",
                app->bt_connected ? "BLE" : "OFF",
                app->speed_str[0] ? app->speed_str : "0");
            canvas_draw_str_aligned(canvas, 32, 70, AlignCenter, AlignBottom, spd_line);
        }

        // Outline "THEN" pill (2, 75, 60, 14)
        canvas_draw_rframe(canvas, 2, 75, 60, 14, 1);
        char pill[80];
        if(app->then_str[0]) {
            if(app->then_dist_str[0]) {
                snprintf(pill, sizeof(pill), "%s %s", app->then_str, app->then_dist_str);
            } else {
                snprintf(pill, sizeof(pill), "%s", app->then_str);
            }
        } else {
            snprintf(
                pill,
                sizeof(pill),
                "%s %skm/h",
                app->bt_connected ? "BLE" : "OFF",
                app->speed_str[0] ? app->speed_str : "0");
        }
        draw_rolling_text(canvas, 5, 85, 54, pill, app->scroll_step, true);

        // Bottom ETA bar (y=97..126)
        canvas_draw_line(canvas, 2, 97, 61, 97);
        canvas_set_font(canvas, FontPrimary);
        canvas_draw_str(canvas, 4, 114, app->eta_str[0] ? app->eta_str : "--");
        canvas_set_font(canvas, FontSecondary);
        canvas_draw_str(
            canvas,
            4,
            125,
            app->rem_dist_str[0] ? app->rem_dist_str : "OK:Map");
        canvas_draw_str_aligned(canvas, 60, 125, AlignRight, AlignBottom, clock_str);
        return;
    }

    // Landscape Turn HUD (2, 2, 124, 34)
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rbox(canvas, 2, 2, 124, 34, 1);
    canvas_set_color(canvas, ColorWhite);
    draw_turn_arrow_at(canvas, app->turn, 0, -12);

    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 36, 18, app->dist_str[0] ? app->dist_str : "--");
    canvas_set_font(canvas, FontSecondary);
    draw_rolling_text(canvas, 36, 31, 86, dir_full, app->scroll_step, false);

    // Middle outline pill (2, 38, 124, 11)
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rframe(canvas, 2, 38, 124, 11, 1);
    const char* then_left = app->then_str[0] ?
                                app->then_str :
                                (app->instr_line2[0] ? app->instr_line2 :
                                                       (app->bt_connected ? "BLE OK" : "WAIT BLE"));
    char right_pill[14];
    if(app->then_dist_str[0]) {
        snprintf(right_pill, sizeof(right_pill), "%.10s", app->then_dist_str);
    } else {
        snprintf(right_pill, sizeof(right_pill), "%sKM/H", app->speed_str[0] ? app->speed_str : "0");
    }
    uint16_t right_w = canvas_string_width(canvas, right_pill);
    size_t avail_w = (right_w + 14 < 120) ? (size_t)(120 - right_w - 8) : 56;
    draw_rolling_text(canvas, 6, 47, avail_w, then_left, app->scroll_step, false);
    canvas_draw_str_aligned(canvas, 122, 47, AlignRight, AlignBottom, right_pill);

    // Bottom ETA bar (y=55..62)
    canvas_draw_str(canvas, 3, 61, app->eta_str[0] ? app->eta_str : "--");
    canvas_draw_str(
        canvas, 30, 61, app->rem_dist_str[0] ? app->rem_dist_str : "OK:MAP");
    canvas_draw_str_aligned(canvas, 125, 61, AlignRight, AlignBottom, clock_str);
}

static int16_t map_x_portrait(int16_t x) {
    // Preserve 1:1 aspect ratio centered at x=32 (from landscape center x=64)
    return clamp_i16((int16_t)(32 + (x - 64)), 2, 61);
}

static int16_t map_y_portrait(int16_t y) {
    // Preserve 1:1 aspect ratio with rider at y=86 (from landscape rider y=44)
    return clamp_i16((int16_t)(86 + (y - 44) * 2), 14, 111);
}

static void draw_line_thick(
    Canvas* canvas,
    int16_t x0,
    int16_t y0,
    int16_t x1,
    int16_t y1,
    int16_t thickness) {
    int16_t dx = x1 - x0;
    int16_t dy = y1 - y0;
    int16_t adx = dx < 0 ? -dx : dx;
    int16_t ady = dy < 0 ? -dy : dy;
    int16_t sx = dx >= 0 ? 1 : -1;
    int16_t sy = dy >= 0 ? 1 : -1;
    int16_t err = adx - ady;
    int16_t half = thickness / 2;

    while(true) {
        if(thickness <= 1) {
            canvas_draw_dot(canvas, x0, y0);
        } else {
            canvas_draw_box(canvas, x0 - half, y0 - half, thickness, thickness);
        }
        if(x0 == x1 && y0 == y1) break;
        int16_t e2 = 2 * err;
        if(e2 > -ady) {
            err -= ady;
            x0 += sx;
        }
        if(e2 < adx) {
            err += adx;
            y0 += sy;
        }
    }
}

static void draw_rider_puck(Canvas* canvas, int16_t cx, int16_t cy) {
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rbox(canvas, cx - 5, cy - 5, 11, 11, 1);
    canvas_set_color(canvas, ColorWhite);
    canvas_draw_dot(canvas, cx, cy - 3);
    canvas_draw_line(canvas, cx - 1, cy - 2, cx + 1, cy - 2);
    canvas_draw_box(canvas, cx - 2, cy - 1, 5, 2);
    canvas_set_color(canvas, ColorBlack);
}

static void draw_turn_node(Canvas* canvas, int16_t cx, int16_t cy) {
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rbox(canvas, cx - 4, cy - 4, 9, 9, 1);
    canvas_set_color(canvas, ColorWhite);
    canvas_draw_rbox(canvas, cx - 2, cy - 2, 5, 5, 1);
    canvas_set_color(canvas, ColorBlack);
}

static void render_map(Canvas* canvas, FlipperNavBleApp* app) {
    char clock_str[8];
    get_rtc_time_str(clock_str, sizeof(clock_str));
    canvas_set_font(canvas, FontSecondary);

    if(app->portrait_mode) {
        // Map grid ticks & cross-street ticks
        for(int16_t gx = 8; gx < 64; gx += 16) {
            for(int16_t gy = 30; gy < 104; gy += 16) {
                canvas_draw_dot(canvas, gx, gy);
            }
        }
        for(int16_t rx = 4; rx < 60; rx += 3) {
            canvas_draw_dot(canvas, rx, 68);
        }

        if(!app->has_map_data) {
            canvas_draw_str_aligned(canvas, 32, 64, AlignCenter, AlignBottom, "No route");
        } else {
            // 5px black outer route corridor
            canvas_set_color(canvas, ColorBlack);
            for(uint8_t i = 1; i < app->map_pt_count; i++) {
                draw_line_thick(
                    canvas,
                    map_x_portrait(app->map_pts[i - 1].x),
                    map_y_portrait(app->map_pts[i - 1].y),
                    map_x_portrait(app->map_pts[i].x),
                    map_y_portrait(app->map_pts[i].y),
                    5);
            }
            // 1px white inner Google Maps core
            canvas_set_color(canvas, ColorWhite);
            for(uint8_t i = 1; i < app->map_pt_count; i++) {
                draw_line_thick(
                    canvas,
                    map_x_portrait(app->map_pts[i - 1].x),
                    map_y_portrait(app->map_pts[i - 1].y),
                    map_x_portrait(app->map_pts[i].x),
                    map_y_portrait(app->map_pts[i].y),
                    1);
            }
            canvas_set_color(canvas, ColorBlack);

            MapPoint end = app->map_pts[app->map_pt_count - 1];
            draw_turn_node(canvas, map_x_portrait(end.x), map_y_portrait(end.y));
            draw_rider_puck(canvas, map_x_portrait(app->user_x), map_y_portrait(app->user_y));
        }

        // Top Google Maps maneuver banner (2, 2, 60, 24)
        canvas_set_color(canvas, ColorBlack);
        canvas_draw_rbox(canvas, 2, 2, 60, 24, 1);
        draw_mini_turn_colored(canvas, app->turn, 6, 5, ColorWhite);
        canvas_set_color(canvas, ColorWhite);
        canvas_draw_str(canvas, 20, 12, app->dist_str[0] ? app->dist_str : "--");
        draw_rolling_text(
            canvas,
            5,
            23,
            54,
            app->full_instr[0] ? app->full_instr : "READY",
            app->scroll_step,
            false);

        // Bottom ETA pill (2, 106, 60, 20)
        canvas_set_color(canvas, ColorBlack);
        canvas_draw_rbox(canvas, 2, 106, 60, 20, 1);
        canvas_set_color(canvas, ColorWhite);
        char f1[28], f2[20];
        snprintf(
            f1,
            sizeof(f1),
            "%s %s",
            app->eta_str[0] ? app->eta_str : "--",
            app->rem_dist_str[0] ? app->rem_dist_str : app->speed_str);
        snprintf(f2, sizeof(f2), "ETA %s", clock_str);
        canvas_draw_str(canvas, 6, 115, f1);
        canvas_draw_str(canvas, 6, 124, f2);
        canvas_set_color(canvas, ColorBlack);
        return;
    }

    // Landscape Map Mode: subtle grid & cross-street ticks
    for(int16_t gx = 10; gx < 128; gx += 18) {
        for(int16_t gy = 18; gy < 52; gy += 12) {
            canvas_draw_dot(canvas, gx, gy);
        }
    }
    for(int16_t rx = 4; rx < 124; rx += 3) {
        canvas_draw_dot(canvas, rx, 35);
    }

    if(!app->has_map_data) {
        canvas_draw_str_aligned(canvas, 64, 36, AlignCenter, AlignBottom, "No route geometry yet");
    } else {
        canvas_set_color(canvas, ColorBlack);
        for(uint8_t i = 1; i < app->map_pt_count; i++) {
            draw_line_thick(
                canvas,
                app->map_pts[i - 1].x,
                app->map_pts[i - 1].y,
                app->map_pts[i].x,
                app->map_pts[i].y,
                5);
        }
        canvas_set_color(canvas, ColorWhite);
        for(uint8_t i = 1; i < app->map_pt_count; i++) {
            draw_line_thick(
                canvas,
                app->map_pts[i - 1].x,
                app->map_pts[i - 1].y,
                app->map_pts[i].x,
                app->map_pts[i].y,
                1);
        }
        canvas_set_color(canvas, ColorBlack);

        MapPoint end = app->map_pts[app->map_pt_count - 1];
        draw_turn_node(canvas, end.x, end.y);
        draw_rider_puck(canvas, app->user_x, app->user_y);
    }

    // Floating Google Maps top maneuver pill (2, 2, 124, 14)
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rbox(canvas, 2, 2, 124, 14, 1);
    draw_mini_turn_colored(canvas, app->turn, 6, 4, ColorWhite);
    canvas_set_color(canvas, ColorWhite);
    const char* map_dist = app->dist_str[0] ? app->dist_str : "--";
    const char* map_dir = app->full_instr[0] ? app->full_instr : "READY";
    canvas_draw_str(canvas, 20, 12, map_dist);
    uint16_t dist_w = canvas_string_width(canvas, map_dist);
    int32_t dir_x = 20 + (int32_t)dist_w + 6;
    if(dir_x < 118) {
        draw_rolling_text(canvas, dir_x, 12, (size_t)(123 - dir_x), map_dir, app->scroll_step, false);
    }

    // Floating bottom ETA strip (2, 52, 124, 10)
    canvas_set_color(canvas, ColorBlack);
    canvas_draw_rbox(canvas, 2, 52, 124, 10, 1);
    canvas_set_color(canvas, ColorWhite);
    char ftr[36];
    snprintf(
        ftr,
        sizeof(ftr),
        "%s  %s",
        app->eta_str[0] ? app->eta_str : "--",
        app->rem_dist_str[0] ? app->rem_dist_str : (app->speed_str[0] ? app->speed_str : "0"));
    canvas_draw_str(canvas, 6, 60, ftr);
    canvas_draw_str_aligned(canvas, 122, 60, AlignRight, AlignBottom, clock_str);
    canvas_set_color(canvas, ColorBlack);
}

static void render_callback(Canvas* canvas, void* ctx) {
    FlipperNavBleApp* app = ctx;
    furi_mutex_acquire(app->mutex, FuriWaitForever);
    canvas_clear(canvas);

    if(!app->has_nav_data) {
        render_waiting(canvas, app);
    } else if(app->view_mode == ViewModeHud) {
        render_hud(canvas, app);
    } else {
        render_map(canvas, app);
    }

    furi_mutex_release(app->mutex);
}

static void input_callback(InputEvent* event, void* ctx) {
    FlipperNavBleApp* app = ctx;
    if(event->type == InputTypeShort) {
        furi_message_queue_put(app->input_queue, event, 0);
    }
}

/* ---------- Main Entry ---------- */

int32_t flipper_nav_ble_app(void* p) {
    UNUSED(p);

    FlipperNavBleApp* app = malloc(sizeof(FlipperNavBleApp));
    memset(app, 0, sizeof(FlipperNavBleApp));

    app->mutex = furi_mutex_alloc(FuriMutexTypeNormal);
    app->input_queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    app->rx_stream = furi_stream_buffer_alloc(RX_STREAM_SIZE, 1);
    app->notifications = furi_record_open(RECORD_NOTIFICATION);
    app->gui = furi_record_open(RECORD_GUI);
    app->bt = furi_record_open(RECORD_BT);

    app->view_mode = ViewModeHud;
    app->vibro_enabled = true;
    app->backlight_mode = BacklightAuto;
    app->running = true;
    update_backlight(app);

    app->view_port = view_port_alloc();
    view_port_draw_callback_set(app->view_port, render_callback, app);
    view_port_input_callback_set(app->view_port, input_callback, app);
    gui_add_view_port(app->gui, app->view_port, GuiLayerFullscreen);

    // Start BLE Serial profile
    bt_disconnect(app->bt);
    furi_delay_ms(200);
    bt_set_status_changed_callback(app->bt, bt_status_callback, app);
    app->ble_profile = bt_profile_start(app->bt, ble_profile_serial, NULL);
    if(app->ble_profile) {
        ble_profile_serial_set_event_callback(
            app->ble_profile, BT_SERIAL_BUF_SIZE, bt_serial_callback, app);
        furi_hal_bt_start_advertising();
    }

    InputEvent event;
    uint8_t chunk[64];
    uint32_t last_bl_check = furi_get_tick();
    uint32_t last_scroll_tick = furi_get_tick();

    while(app->running) {
        if((furi_get_tick() - last_bl_check) >= furi_ms_to_ticks(5000)) {
            furi_mutex_acquire(app->mutex, FuriWaitForever);
            update_backlight(app);
            furi_mutex_release(app->mutex);
            last_bl_check = furi_get_tick();
        }
        if(app->has_nav_data && (furi_get_tick() - last_scroll_tick) >= furi_ms_to_ticks(240)) {
            furi_mutex_acquire(app->mutex, FuriWaitForever);
            app->scroll_step++;
            furi_mutex_release(app->mutex);
            last_scroll_tick = furi_get_tick();
            view_port_update(app->view_port);
        }
        // Reclaim BLE serial RX after firmware's BT service finishes connection init
        if(app->need_reclaim && app->ble_profile) {
            furi_delay_ms(100);
            ble_profile_serial_set_event_callback(
                app->ble_profile, BT_SERIAL_BUF_SIZE, bt_serial_callback, app);
            app->need_reclaim = false;
        }
        // Keep BLE advertising alive after unexpected peer disconnect
        if(app->need_advertise && app->ble_profile && !app->bt_connected) {
            furi_delay_ms(100);
            furi_hal_bt_start_advertising();
            app->need_advertise = false;
        }
        if(app->bt_state_changed) {
            app->bt_state_changed = false;
            view_port_update(app->view_port);
        }

        // Read incoming BLE stream bytes
        size_t n = furi_stream_buffer_receive(app->rx_stream, chunk, sizeof(chunk), 0);
        if(n > 0) {
            furi_mutex_acquire(app->mutex, FuriWaitForever);
            for(size_t i = 0; i < n; i++) {
                char c = (char)chunk[i];
                if(c == '\n') {
                    app->line_buf[app->line_pos] = '\0';
                    parse_packet(app, app->line_buf);
                    app->line_pos = 0;
                } else if(c != '\r' && app->line_pos < LINE_MAX_LEN - 1) {
                    app->line_buf[app->line_pos++] = c;
                }
            }
            furi_mutex_release(app->mutex);
            view_port_update(app->view_port);
        }

        // Handle buttons
        if(furi_message_queue_get(app->input_queue, &event, 50) == FuriStatusOk) {
            furi_mutex_acquire(app->mutex, FuriWaitForever);
            if(event.key == InputKeyBack) {
                app->running = false;
            } else if(event.key == InputKeyOk) {
                app->view_mode = (app->view_mode == ViewModeHud) ? ViewModeMap : ViewModeHud;
            } else if(event.key == InputKeyLeft || event.key == InputKeyRight) {
                app->portrait_mode = !app->portrait_mode;
                view_port_set_orientation(
                    app->view_port,
                    app->portrait_mode ? ViewPortOrientationVertical : ViewPortOrientationHorizontal);
            } else if(event.key == InputKeyUp) {
                app->vibro_enabled = !app->vibro_enabled;
            } else if(event.key == InputKeyDown) {
                app->backlight_mode = (BacklightMode)((app->backlight_mode + 1) % 3);
                update_backlight(app);
            }
            furi_mutex_release(app->mutex);
            view_port_update(app->view_port);
        }
    }

    // Restore default BT profile and auto backlight cleanly
    notification_message(app->notifications, &sequence_display_backlight_enforce_auto);
    bt_set_status_changed_callback(app->bt, NULL, NULL);
    if(app->ble_profile) {
        ble_profile_serial_set_event_callback(app->ble_profile, 0, NULL, NULL);
    }
    bt_disconnect(app->bt);
    furi_delay_ms(200);
    bt_profile_restore_default(app->bt);

    gui_remove_view_port(app->gui, app->view_port);
    view_port_free(app->view_port);
    furi_record_close(RECORD_BT);
    furi_record_close(RECORD_GUI);
    furi_record_close(RECORD_NOTIFICATION);
    furi_stream_buffer_free(app->rx_stream);
    furi_message_queue_free(app->input_queue);
    furi_mutex_free(app->mutex);
    free(app);

    return 0;
}