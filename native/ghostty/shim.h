// The small C surface between the JNI layer and the public libghostty-vt C ABI.
#ifndef REXPOCKET_SHIM_H
#define REXPOCKET_SHIM_H
#include <ghostty/vt.h>
#include <stddef.h>
#include <stdint.h>

typedef void (*ApcFn)(void *, const uint8_t *, size_t);
// Clipboard destinations (matching GhosttyClipboardLocation) and per-payload byte cap.
#define RP_CLIPBOARD_STANDARD  0
#define RP_CLIPBOARD_SELECTION 1
#define RP_CLIPBOARD_PRIMARY   2
#define RP_CLIPBOARD_MAX_BYTES (512u * 1024u)

// Clipboard write callback: borrowed UTF-8 text bytes; returns non-zero on success.
typedef int (*ClipboardWriteFn)(void *userdata, int location, const uint8_t *data, size_t len);
// Clipboard read callback: sets *out_data (malloc'd, freed by caller) and *out_len; returns non-zero if text is available.
// When list_only is non-zero, returning non-zero indicates text/plain is available (*out_data may remain NULL).
typedef int (*ClipboardReadFn)(void *userdata, int location, int list_only, uint8_t **out_data, size_t *out_len);
// PTY reply bytes produced strictly by clipboard protocol responses (OSC 52 read, OSC 5522).
typedef void (*PtyReplyFn)(void *userdata, const uint8_t *bytes, size_t len);

typedef struct {
  ApcFn apc;
  ClipboardWriteFn clipboard_write;
  ClipboardReadFn clipboard_read;
  PtyReplyFn pty_reply;
} RpWriteCallbacks;
typedef void (*CellFn)(void *, uint16_t, uint16_t, const uint32_t *, size_t,
                       const uint8_t *, const uint8_t *, uint32_t, uint8_t, const uint8_t *, size_t);
// One Kitty graphics placement on screen, as the render state works it out. Positions are cells of
// the viewport (they can be negative for an image partly scrolled out); sizes and offsets are in the
// terminal's own pixels, which are cell_width_px by cell_height_px a cell.
typedef struct {
  uint32_t image_id;
  uint64_t generation;
  int32_t layer, z, column, row;
  uint32_t offset_x, offset_y, width, height;
  uint32_t source_x, source_y, source_width, source_height;
} RpImage;
typedef void (*ImageFn)(void *, const RpImage *);

typedef struct {
  uint16_t columns, rows, cursor_x, cursor_y;
  uint8_t cursor_visible, foreground[3], background[3];
  uint64_t scroll_total, scroll_offset, scroll_visible;
  uint8_t input_flags;
  uint8_t cursor_style;  // GhosttyRenderStateCursorVisualStyle
  uint32_t cell_width_px, cell_height_px;  // the cell size images are measured in; 0 before one is set
} RpFrame;
typedef struct RpTerminal RpTerminal;

// Cell flag bits reported to CellFn.
#define RP_CELL_BOLD (1u << 0)
#define RP_CELL_ITALIC (1u << 1)
#define RP_CELL_FAINT (1u << 2)
#define RP_CELL_INVERSE (1u << 3)
#define RP_CELL_INVISIBLE (1u << 4)
#define RP_CELL_STRIKETHROUGH (1u << 5)
#define RP_CELL_UNDERLINE (1u << 6)
#define RP_CELL_FG_DEFAULT (1u << 7)
#define RP_CELL_BG_DEFAULT (1u << 8)
#define RP_CELL_WRAPPED (1u << 27)
// RpFrame.input_flags bits.
#define RP_INPUT_MOUSE 1
#define RP_INPUT_ALT_SCREEN 2
#define RP_INPUT_ALT_SCROLL 4
#define RP_INPUT_CURSOR_APP 8

int rp_new(uint16_t cols, uint16_t rows, RpTerminal **out);
// A stream's snapshot arrives a piece at a time: over SSH as many small writes. The decoder keeps
// the bytes that have arrived and asks libghostty only for what is complete: the screen once its
// READY record is in, then the history once FINISH is.
typedef struct RpDecoder RpDecoder;

// 0 when there is no decoder to be had.
int rp_decoder_new(RpDecoder **out);
// Appends snapshot bytes that arrived: 0, 1 once the screen (READY) is in, 2 once all of it is, or
// -1 when this is not a snapshot this build can read.
int rp_decoder_feed(RpDecoder *d, const uint8_t *bytes, size_t len);
// The terminal restored through the screen, its history still to come; NULL before READY arrives or
// when the snapshot cannot be read. Release it with rp_free.
RpTerminal *rp_decoder_ready(RpDecoder *d);
// Restores up to max_pages history pages: the rows they added, -1 once the history is all there, or
// -2 when it cannot be read.
int rp_decoder_next(RpDecoder *d, int max_pages);
void rp_decoder_free(RpDecoder *d);
void rp_free(RpTerminal *t);
int rp_write(RpTerminal *t, const uint8_t *bytes, size_t len, size_t *consumed,
             const RpWriteCallbacks *callbacks, void *userdata);
int rp_resize(RpTerminal *t, uint16_t cols, uint16_t rows, uint32_t cw, uint32_t ch);
int rp_color(RpTerminal *t, int which, const uint8_t *rgb);
// count <= 16 RGB triples for the first palette entries; the rest keep the library's built-in
// defaults. Passing NULL or count == 0 resets the whole default palette.
int rp_palette(RpTerminal *t, const uint8_t *rgb, size_t count);
void rp_scroll(RpTerminal *t, int32_t lines, int bottom);
int rp_wheel(RpTerminal *t, int down, int col, int row, uint32_t cw, uint32_t ch, uint8_t *out, size_t capacity, size_t *len);
int rp_click(RpTerminal *t, int col, int row, uint32_t cw, uint32_t ch, uint8_t *out, size_t capacity, size_t *len);
int rp_frame(RpTerminal *t, RpFrame *frame, CellFn callback, ImageFn images, void *userdata);

// The decoded pixels of a stored Kitty image, borrowed until the terminal next changes.
// GHOSTTY_NO_VALUE when there is no such image or its pixels have not all arrived.
int rp_image_pixels(RpTerminal *t, uint32_t image_id, uint32_t *width, uint32_t *height,
                    GhosttyKittyImageFormat *format, const uint8_t **pixels, size_t *len);

// The link under a viewport cell; *len is 0 when there is none, or the size needed on OUT_OF_SPACE.
int rp_hyperlink(RpTerminal *t, int col, int row, uint8_t *out, size_t capacity, size_t *len);
// Encodes an Android key event the way the terminal's current modes ask for.
int rp_key(RpTerminal *t, int android_keycode, int repeat, int android_meta,
           const char *utf8, size_t utf8_len, uint32_t unshifted_codepoint,
           uint8_t *out, size_t capacity, size_t *len);
#endif
