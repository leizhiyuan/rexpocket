// Public libghostty-vt C ABI only. The JNI-facing ABI (shim.h) is deliberately small.
#include <stdlib.h>
#include <string.h>

#include "shim.h"

typedef struct RpTerminal {
  GhosttyTerminal terminal;
  GhosttyRenderState render;
  GhosttyRenderStateRowIterator rows;
  GhosttyRenderStateRowCells cells;
  GhosttyRenderStateImageIterator images;
  RpWriteCallbacks callbacks;
  void *userdata;
} RpTerminal;

void rp_free(RpTerminal *t) {
  if (!t) return;
  ghostty_render_state_image_iterator_free(t->images);
  ghostty_render_state_row_cells_free(t->cells);
  ghostty_render_state_row_iterator_free(t->rows);
  ghostty_render_state_free(t->render);
  ghostty_terminal_free(t->terminal);
  free(t);
}
static void unknown(GhosttyTerminal terminal, void *userdata,
                    const GhosttyTerminalUnknownSequence *sequence) {
  (void)terminal;
  RpTerminal *t = userdata;
  if (sequence->tag == GHOSTTY_TERMINAL_UNKNOWN_SEQUENCE_APC &&
      !sequence->value.apc.truncated && t->callbacks.apc) {
    GhosttyString s = sequence->value.apc.content;
    t->callbacks.apc(t->userdata, (const uint8_t *)s.ptr, s.len);
  }
}
static int ascii_eq_ignore_case(const uint8_t *a, size_t len, const char *b) {
  for (size_t i = 0; i < len; i++) {
    uint8_t ca = a[i];
    uint8_t cb = (uint8_t)b[i];
    if (cb == '\0') return 0;
    if (ca >= 'A' && ca <= 'Z') ca += 'a' - 'A';
    if (cb >= 'A' && cb <= 'Z') cb += 'a' - 'A';
    if (ca != cb) return 0;
  }
  return b[len] == '\0';
}
static int is_text_plain_mime(GhosttyString mime) {
  if (!mime.ptr || mime.len < 10) return 0;
  if (!ascii_eq_ignore_case(mime.ptr, 10, "text/plain")) return 0;
  return mime.len == 10 || mime.ptr[10] == ';';
}
static int wants_text_plain_mime(const GhosttyString *mimes, size_t mimes_len) {
  if (mimes_len == 0 || !mimes) return 1;
  for (size_t i = 0; i < mimes_len; i++) {
    GhosttyString m = mimes[i];
    if (is_text_plain_mime(m)) return 1;
    if (m.ptr && (ascii_eq_ignore_case(m.ptr, m.len, "text/*") ||
                  ascii_eq_ignore_case(m.ptr, m.len, "*") ||
                  ascii_eq_ignore_case(m.ptr, m.len, "*/*"))) {
      return 1;
    }
  }
  return 0;
}
static int is_clipboard_pty_reply(const uint8_t *bytes, size_t len) {
  if (!bytes) return 0;
  if (len >= 5 && memcmp(bytes, "\x1b]52;", 5) == 0) return 1;
  if (len >= 7 && memcmp(bytes, "\x1b]5522;", 7) == 0) return 1;
  return 0;
}
static void on_write_pty(GhosttyTerminal terminal, void *userdata, const uint8_t *bytes, size_t len) {
  (void)terminal;
  RpTerminal *t = userdata;
  if (t && t->callbacks.pty_reply && is_clipboard_pty_reply(bytes, len)) {
    t->callbacks.pty_reply(t->userdata, bytes, len);
  }
}
static void on_clipboard_write(GhosttyTerminal terminal, void *userdata,
                               const GhosttyClipboardWrite *write) {
  (void)terminal;
  RpTerminal *t = userdata;
  if (!t || !write || !t->callbacks.clipboard_write) return;
  GhosttyClipboardWriteReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardWriteReply);
  if (write->location != GHOSTTY_CLIPBOARD_LOCATION_STANDARD &&
      write->location != GHOSTTY_CLIPBOARD_LOCATION_SELECTION) {
    reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_UNSUPPORTED;
  } else if (write->contents_len == 0) {
    // Ignore clear requests on mobile so remote programs don't wipe the user's clipboard.
    reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;
  } else {
    const GhosttyClipboardContent *text = NULL;
    for (size_t i = 0; i < write->contents_len; i++) {
      if (is_text_plain_mime(write->contents[i].mime)) {
        text = &write->contents[i];
        break;
      }
    }
    if (!text) {
      reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_UNSUPPORTED;
    } else if (text->data.len > RP_CLIPBOARD_MAX_BYTES) {
      reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_INVALID_DATA;
    } else if (text->data.len == 0) {
      reply.result = GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS;
    } else {
      int ok = t->callbacks.clipboard_write(t->userdata, (int)write->location,
                                            text->data.ptr, text->data.len);
      reply.result = ok ? GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS
                        : GHOSTTY_CLIPBOARD_WRITE_RESULT_IO_ERROR;
    }
  }
  write->reply(write, &reply);
}
static void on_clipboard_read(GhosttyTerminal terminal, void *userdata,
                              const GhosttyClipboardRead *read) {
  (void)terminal;
  RpTerminal *t = userdata;
  if (!t || !read || !t->callbacks.clipboard_read) return;
  GhosttyClipboardReadReply reply = GHOSTTY_INIT_SIZED(GhosttyClipboardReadReply);
  uint8_t *owned = NULL;
  size_t owned_len = 0;
  GhosttyString text_mime = { .ptr = (const uint8_t *)"text/plain", .len = 10 };
  GhosttyClipboardContent content;
  if (read->location != GHOSTTY_CLIPBOARD_LOCATION_STANDARD &&
      read->location != GHOSTTY_CLIPBOARD_LOCATION_SELECTION) {
    reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_UNSUPPORTED;
  } else if (!read->list && !wants_text_plain_mime(read->mimes, read->mimes_len)) {
    reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_UNSUPPORTED;
  } else {
    int ok = t->callbacks.clipboard_read(t->userdata, (int)read->location,
                                         read->list ? 1 : 0, &owned, &owned_len);
    if (owned && owned_len > RP_CLIPBOARD_MAX_BYTES) {
      reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_IO_ERROR;
    } else if (read->list) {
      reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_SUCCESS;
      if (ok) {
        reply.available = &text_mime;
        reply.available_len = 1;
      }
    } else {
      reply.result = GHOSTTY_CLIPBOARD_READ_RESULT_SUCCESS;
      if (ok && owned && owned_len > 0) {
        content.mime = text_mime;
        content.data.ptr = owned;
        content.data.len = owned_len;
        reply.contents = &content;
        reply.contents_len = 1;
      }
    }
  }
  read->reply(read, &reply);
  free(owned);
}
static int configure(RpTerminal *t) {
  size_t limit = 65536;
  size_t clip_limit = RP_CLIPBOARD_MAX_BYTES;
  int r = ghostty_terminal_set(t->terminal, GHOSTTY_TERMINAL_OPT_USERDATA, t);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_UNKNOWN_SEQUENCE, (const void *)unknown);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_UNKNOWN_MAX_BYTES, &limit);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES, &limit);
  // WRITE_PTY only forwards clipboard protocol replies (OSC 52 read, OSC 5522);
  // all other terminal queries remain answered by the server's canonical terminal.
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)on_write_pty);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE, (const void *)on_clipboard_write);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_CLIPBOARD_READ, (const void *)on_clipboard_read);
  if (r == 0) r = ghostty_terminal_set(t->terminal,
      GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE_MAX_BYTES, &clip_limit);
  const GhosttyTerminalData defaults[] = {GHOSTTY_TERMINAL_DATA_COLOR_FOREGROUND_DEFAULT,
      GHOSTTY_TERMINAL_DATA_COLOR_BACKGROUND_DEFAULT};
  const GhosttyTerminalOption color_options[] = {GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND,
      GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND};
  for (int i=0; r==0 && i<2; i++) {
    GhosttyColorRgb value;
    int present=ghostty_terminal_get(t->terminal,defaults[i],&value);
    if (present==GHOSTTY_NO_VALUE) {
      value=(GhosttyColorRgb){i==0?255:0,i==0?255:0,i==0?255:0};
      r=ghostty_terminal_set(t->terminal,color_options[i],&value);
    } else if(present!=0) r=present;
  }
  if (r == 0) r = ghostty_render_state_new(NULL, &t->render);
  if (r == 0) r = ghostty_render_state_row_iterator_new(NULL, &t->rows);
  if (r == 0) r = ghostty_render_state_row_cells_new(NULL, &t->cells);
  if (r == 0) r = ghostty_render_state_image_iterator_new(NULL, &t->images);
  return r;
}
int rp_new(uint16_t cols, uint16_t rows, RpTerminal **out) {
  *out = NULL;
  RpTerminal *t = calloc(1, sizeof(*t));
  if (!t) return GHOSTTY_OUT_OF_MEMORY;
  int r = ghostty_terminal_new(NULL, &t->terminal, cols, rows);
  if (r == 0) r = configure(t);
  if (r != 0) { rp_free(t); return r; }
  *out = t;
  return 0;
}
// ---- Snapshots ----------------------------------------------------------------------------
// A snapshot arrives a piece at a time - over SSH as many small writes - so the decoder keeps the
// bytes that have arrived and asks libghostty only for what is complete, never reading past what is
// there: the screen as soon as its READY record is in, the history once FINISH is.
//
// The framing is the one libghostty-vt at the revision in native/ghostty/source.json writes: an
// envelope of "GHOSTSNP" and a u16 version, then records of a u16 tag, a u32 payload length, a u32
// CRC and the payload.
enum {
  RP_SNAPSHOT_VERSION = 1,
  RP_TAG_READY = 5,
  RP_TAG_FINISH = 6,
  RP_ENVELOPE = 10,
  RP_RECORD_HEADER = 10,
};

struct RpDecoder {
  uint8_t *bytes;
  size_t len, cap;
  size_t read;      // how far libghostty has read
  size_t scanned;   // the start of the first record not yet seen whole
  size_t ready_end;  // just past READY, once it has arrived
  size_t finish_end; // just past FINISH, once it has arrived
  GhosttySnapshotDecoder decoder;
  size_t limit;        // the restored terminal's history limit in rows, 0 when it keeps none
  size_t primary_rows; // history rows restored to the primary screen
  int started, failed, finished;
};

static bool decoder_read(void *userdata, uint8_t *buf, size_t len, size_t *out_len) {
  RpDecoder *d = userdata;
  size_t n = d->len - d->read;
  if (n > len) n = len;
  memcpy(buf, d->bytes + d->read, n);
  d->read += n;
  *out_len = n;
  return true;
}

static void scan_records(RpDecoder *d) {
  if (d->scanned == 0) {
    // Told apart from the first byte that differs, so a stream that does not start with a snapshot
    // this can read is shown as ordinary output without waiting for more of it.
    size_t magic = d->len < 8 ? d->len : 8;
    if (memcmp(d->bytes, "GHOSTSNP", magic) != 0) {
      d->failed = 1;
      return;
    }
    if (d->len < RP_ENVELOPE) return;
    if ((d->bytes[8] | d->bytes[9] << 8) != RP_SNAPSHOT_VERSION) {
      d->failed = 1;
      return;
    }
    d->scanned = RP_ENVELOPE;
  }
  while (!d->finish_end && d->len - d->scanned >= RP_RECORD_HEADER) {
    const uint8_t *p = d->bytes + d->scanned;
    uint16_t tag = (uint16_t)(p[0] | p[1] << 8);
    uint32_t payload = (uint32_t)p[2] | (uint32_t)p[3] << 8 | (uint32_t)p[4] << 16 |
                       (uint32_t)p[5] << 24;
    size_t end = d->scanned + RP_RECORD_HEADER + payload;
    if (end > d->len) return;
    d->scanned = end;
    if (tag == RP_TAG_READY) d->ready_end = end;
    if (tag == RP_TAG_FINISH) d->finish_end = end;
  }
}

int rp_decoder_new(RpDecoder **out) {
  *out = NULL;
  RpDecoder *d = calloc(1, sizeof(*d));
  if (!d) return GHOSTTY_OUT_OF_MEMORY;
  GhosttyReader reader = {.read = decoder_read, .userdata = d};
  int r = ghostty_snapshot_decoder_new(NULL, &d->decoder, reader);
  if (r != 0) {
    free(d);
    return r;
  }
  // History pages are compressed as they land: a deep scrollback would otherwise hold every row it
  // was handed, which is the memory this decoder exists to avoid.
  bool compress = true;
  ghostty_snapshot_decoder_set(d->decoder, GHOSTTY_SNAPSHOT_DECODER_OPT_COMPRESS_HISTORY, &compress);
  *out = d;
  return 0;
}

int rp_decoder_feed(RpDecoder *d, const uint8_t *bytes, size_t len) {
  if (!d || d->failed) return -1;
  if (d->len + len > d->cap) {
    size_t cap = d->cap ? d->cap : 64 * 1024;
    while (cap < d->len + len) cap *= 2;
    uint8_t *grown = realloc(d->bytes, cap);
    if (!grown) {
      d->failed = 1;
      return -1;
    }
    d->bytes = grown;
    d->cap = cap;
  }
  memcpy(d->bytes + d->len, bytes, len);
  d->len += len;
  scan_records(d);
  if (d->failed) return -1;
  return d->finish_end ? 2 : d->ready_end ? 1 : 0;
}

RpTerminal *rp_decoder_ready(RpDecoder *d) {
  if (!d || d->failed || d->started || !d->ready_end) return NULL;
  d->started = 1;
  RpTerminal *t = calloc(1, sizeof(*t));
  if (!t) {
    d->failed = 1;
    return NULL;
  }
  if (ghostty_snapshot_decoder_ready(d->decoder, &t->terminal) != 0 || !t->terminal ||
      configure(t) != 0) {
    d->failed = 1;
    rp_free(t);
    return NULL;
  }
  size_t limit = 0;
  if (ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_SCROLLBACK_MAX_LINES, &limit) != 0) {
    limit = 0;
  }
  d->limit = limit;
  return t;
}

int rp_decoder_next(RpDecoder *d, int max_pages) {
  if (!d) return -2;
  if (d->finished) return -1;
  if (d->failed || !d->started || !d->finish_end) return -2;
  int rows = 0;
  for (int i = 0; i < max_pages; i++) {
    int r = ghostty_snapshot_decoder_next(d->decoder);
    if (r == GHOSTTY_NO_VALUE) {
      d->finished = 1;
      return rows > 0 ? rows : -1;
    }
    if (r != 0) {
      d->failed = 1;
      return rows > 0 ? rows : -2;
    }
    GhosttySnapshotDecoderProgressKind kind = GHOSTTY_SNAPSHOT_DECODER_PROGRESS_KIND_PAGE;
    ghostty_snapshot_decoder_get(d->decoder, GHOSTTY_SNAPSHOT_DECODER_DATA_PROGRESS_KIND, &kind);
    if (kind != GHOSTTY_SNAPSHOT_DECODER_PROGRESS_KIND_PAGE) continue;
    size_t n = 0;
    GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
    ghostty_snapshot_decoder_get(d->decoder, GHOSTTY_SNAPSHOT_DECODER_DATA_PROGRESS_ROWS, &n);
    ghostty_snapshot_decoder_get(d->decoder, GHOSTTY_SNAPSHOT_DECODER_DATA_PROGRESS_SCREEN, &screen);
    rows += (int)n;
    if (screen == GHOSTTY_TERMINAL_SCREEN_PRIMARY) d->primary_rows += n;
    // Pages come newest first, so once the primary screen holds as many rows as the terminal keeps,
    // the older ones would only be dropped: that is the end of the history worth restoring.
    if (d->limit && d->primary_rows >= d->limit) {
      d->finished = 1;
      return rows;
    }
  }
  return rows;
}

void rp_decoder_free(RpDecoder *d) {
  if (!d) return;
  ghostty_snapshot_decoder_free(d->decoder);
  free(d->bytes);
  free(d);
}
int rp_write(RpTerminal *t, const uint8_t *bytes, size_t len, size_t *consumed,
             const RpWriteCallbacks *callbacks, void *userdata) {
  if (callbacks) t->callbacks = *callbacks;
  else memset(&t->callbacks, 0, sizeof(t->callbacks));
  t->userdata = userdata;
  GhosttyTerminalWriteStop stop = GHOSTTY_INIT_SIZED(GhosttyTerminalWriteStop);
  int r = ghostty_terminal_vt_write_until(t->terminal, bytes, len,
      GHOSTTY_TERMINAL_BOUNDARY_APC_END, &stop);
  memset(&t->callbacks, 0, sizeof(t->callbacks));
  t->userdata = NULL;
  if (r == GHOSTTY_NO_VALUE) { *consumed = len; return 0; }
  *consumed = stop.consumed;
  return r;
}
int rp_resize(RpTerminal *t, uint16_t cols, uint16_t rows, uint32_t cw, uint32_t ch) {
  return ghostty_terminal_resize(t->terminal, cols, rows, cw, ch);
}
int rp_color(RpTerminal *t, int which, const uint8_t *rgb) {
  const GhosttyTerminalOption options[] = {GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND,
      GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR,
      GHOSTTY_TERMINAL_OPT_COLOR_PALETTE};
  if (which < 0 || which > 3) return GHOSTTY_INVALID_VALUE;
  GhosttyColorRgb color;
  // RenderState only updates fg/bg together when both defaults are set.
  // These are Ghostty RenderState.empty's built-in fallback colors.
  const uint8_t fallback[3] = {which == 0 ? 255 : 0, which == 0 ? 255 : 0, which == 0 ? 255 : 0};
  if (!rgb && which < 2) rgb = fallback;
  if (rgb) { color.r=rgb[0]; color.g=rgb[1]; color.b=rgb[2]; }
  return ghostty_terminal_set(t->terminal, options[which], rgb ? &color : NULL);
}

// The first `count` entries of the 256-colour palette, so the ones a program names by number
// (0-15 for the ANSI colours) come out in the colours the app's theme asks for. The rest keep the
// library's built-in defaults; resetting first ensures prior custom or snapshot defaults do not
// leak into unmentioned slots while preserving OSC 4 overrides. NULL or count == 0 resets all 256.
int rp_palette(RpTerminal *t, const uint8_t *rgb, size_t count) {
  if (count > 16 || (count > 0 && !rgb)) return GHOSTTY_INVALID_VALUE;
  int r = ghostty_terminal_set(t->terminal, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, NULL);
  if (r != 0 || count == 0) return r;
  GhosttyColorRgb palette[256];
  r = ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE_DEFAULT, palette);
  if (r != 0) return r;
  for (size_t i = 0; i < count; i++) {
    palette[i].r = rgb[i * 3];
    palette[i].g = rgb[i * 3 + 1];
    palette[i].b = rgb[i * 3 + 2];
  }
  return ghostty_terminal_set(t->terminal, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, palette);
}

void rp_scroll(RpTerminal *t, int32_t lines, int bottom) {
  GhosttyTerminalScrollViewport behavior = {0};
  behavior.tag = bottom ? GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM : GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA;
  behavior.value.delta = lines;
  ghostty_terminal_scroll_viewport(t->terminal, behavior);
}
int rp_input_flags(RpTerminal *t, uint8_t *flags) {
  bool mouse=false;
  GhosttyTerminalScreen screen=GHOSTTY_TERMINAL_SCREEN_PRIMARY;
  GhosttyTerminalModeConfig alt={.mode=GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL},cursor={.mode=GHOSTTY_MODE_CURSOR_KEYS};
  int r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING,&mouse);
  if(r==0) r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN,&screen);
  if(r==0) r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_MODE,&alt);
  if(r==0) r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_MODE,&cursor);
  *flags=(mouse?1:0)|(screen==GHOSTTY_TERMINAL_SCREEN_ALTERNATE?2:0)|(alt.value?4:0)|(cursor.value?8:0);
  return r;
}
static int rp_mouse(RpTerminal *t,GhosttyMouseButton button,int release,int col,int row,uint32_t cw,uint32_t ch,uint8_t *out,size_t capacity,size_t *len) {
  GhosttyMouseEncoder encoder=NULL;GhosttyMouseEvent event=NULL;
  uint16_t cols=0,rows=0;*len=0;
  int r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_COLS,&cols);
  if(r==0) r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_ROWS,&rows);
  if(r==0) r=ghostty_mouse_encoder_new(NULL,&encoder);
  if(r==0) r=ghostty_mouse_event_new(NULL,&event);
  if(r==0) {
    if(col<0)col=0;if(col>=cols)col=cols-1;if(row<0)row=0;if(row>=rows)row=rows-1;
    if(cw==0)cw=1;if(ch==0)ch=1;
    GhosttyMouseEncoderSize geometry=GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
    geometry.screen_width=cols*cw;geometry.screen_height=rows*ch;geometry.cell_width=cw;geometry.cell_height=ch;
    r=ghostty_mouse_encoder_set_from_terminal(encoder,t->terminal);
    if(r==0) r=ghostty_mouse_encoder_set(encoder,GHOSTTY_MOUSE_ENCODER_OPT_SIZE,&geometry);
    if(r==0) r=ghostty_mouse_event_set_action(event,GHOSTTY_MOUSE_ACTION_PRESS);
    if(r==0) r=ghostty_mouse_event_set_button(event,button);
    if(r==0) r=ghostty_mouse_event_set_position(event,(GhosttyMousePosition){(col+.5f)*cw,(row+.5f)*ch});
    if(r==0) r=ghostty_mouse_encoder_encode(encoder,event,out,capacity,len);
    if(r==0 && release && *len<=capacity) {
      size_t tail=0;
      r=ghostty_mouse_event_set_action(event,GHOSTTY_MOUSE_ACTION_RELEASE);
      if(r==0) r=ghostty_mouse_encoder_encode(encoder,event,out+*len,capacity-*len,&tail);
      if(r==0) *len+=tail;
    }
  }
  ghostty_mouse_event_free(event);ghostty_mouse_encoder_free(encoder);return r;
}
int rp_wheel(RpTerminal *t,int down,int col,int row,uint32_t cw,uint32_t ch,uint8_t *out,size_t capacity,size_t *len) {
  return rp_mouse(t,down?GHOSTTY_MOUSE_BUTTON_FIVE:GHOSTTY_MOUSE_BUTTON_FOUR,0,col,row,cw,ch,out,capacity,len);
}
int rp_click(RpTerminal *t,int col,int row,uint32_t cw,uint32_t ch,uint8_t *out,size_t capacity,size_t *len) {
  return rp_mouse(t,GHOSTTY_MOUSE_BUTTON_LEFT,1,col,row,cw,ch,out,capacity,len);
}
// Every Kitty image the last update put on screen, in no particular order.
static int rp_images(RpTerminal *t, ImageFn callback, void *userdata) {
  int r = ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_IMAGE_ITERATOR, &t->images);
  if (r != 0) return r;
  while (ghostty_render_state_image_iterator_next(t->images)) {
    GhosttyImageProtocol protocol = 0;
    r = ghostty_render_state_image_get(t->images, GHOSTTY_RENDER_STATE_IMAGE_DATA_PROTOCOL, &protocol);
    if (r != 0) return r;
    // A protocol a later libghostty adds is skipped, not drawn wrongly.
    if (protocol != GHOSTTY_IMAGE_PROTOCOL_KITTY) continue;
    RpImage image = {0};
    GhosttyImageLayer layer = 0;
    const GhosttyRenderStateImageData keys[] = {
        GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_ID, GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_GENERATION,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_LAYER, GHOSTTY_RENDER_STATE_IMAGE_DATA_Z,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_COL, GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_ROW,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_X, GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_Y,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_WIDTH, GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_HEIGHT,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_X, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_Y,
        GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_WIDTH, GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_HEIGHT,
    };
    void *values[] = {
        &image.image_id, &image.generation, &layer, &image.z, &image.column, &image.row,
        &image.offset_x, &image.offset_y, &image.width, &image.height,
        &image.source_x, &image.source_y, &image.source_width, &image.source_height,
    };
    r = ghostty_render_state_image_get_multi(t->images, sizeof(keys) / sizeof(keys[0]), keys, values, NULL);
    if (r != 0) return r;
    image.layer = (int32_t)layer;
    callback(userdata, &image);
  }
  return 0;
}

int rp_image_pixels(RpTerminal *t, uint32_t image_id, uint32_t *width, uint32_t *height,
                    GhosttyKittyImageFormat *format, const uint8_t **pixels, size_t *len) {
  GhosttyKittyGraphics graphics = NULL;
  int r = ghostty_terminal_get(t->terminal, GHOSTTY_TERMINAL_DATA_KITTY_GRAPHICS, &graphics);
  if (r != 0) return r;
  if (!graphics) return GHOSTTY_NO_VALUE;
  GhosttyKittyGraphicsImage image = ghostty_kitty_graphics_image(graphics, image_id);
  if (!image) return GHOSTTY_NO_VALUE;
  GhosttyString data = {0};
  r = ghostty_kitty_graphics_image_get(image, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_WIDTH, width);
  if (r == 0) r = ghostty_kitty_graphics_image_get(image, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_HEIGHT, height);
  if (r == 0) r = ghostty_kitty_graphics_image_get(image, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_FORMAT, format);
  if (r == 0) r = ghostty_kitty_graphics_image_get(image, GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_PIXELS, &data);
  if (r != 0) return r;
  *pixels = data.ptr;
  *len = data.len;
  return 0;
}

int rp_frame(RpTerminal *t, RpFrame *frame, CellFn callback, ImageFn images, void *userdata) {
  int r = ghostty_render_state_update(t->render, t->terminal);
  if (r != 0) return r;
  GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
  GhosttyRenderStateCursor cursor = GHOSTTY_INIT_SIZED(GhosttyRenderStateCursor);
#define GET(key,out) do { r=ghostty_render_state_get(t->render,key,out); if(r!=0)return r; } while(0)
  GET(GHOSTTY_RENDER_STATE_DATA_COLS,&frame->columns);
  GET(GHOSTTY_RENDER_STATE_DATA_ROWS,&frame->rows);
  GET(GHOSTTY_RENDER_STATE_DATA_COLORS,&colors);
  GET(GHOSTTY_RENDER_STATE_DATA_CURSOR,&cursor);
  GhosttyTerminalScrollbar scrollbar = {0};
  r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_SCROLLBAR,&scrollbar);
  if(r!=0)return r;
  frame->scroll_total=scrollbar.total;
  frame->scroll_offset=scrollbar.offset;
  frame->scroll_visible=scrollbar.len;
  r=rp_input_flags(t,&frame->input_flags);if(r!=0)return r;
  frame->cursor_x=cursor.viewport_x; frame->cursor_y=cursor.viewport_y;
  frame->cursor_visible=cursor.visible && cursor.viewport_has_value;
  frame->cursor_style=(uint8_t)cursor.visual_style;
  uint32_t width_px=0,height_px=0;
  r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_WIDTH_PX,&width_px);if(r!=0)return r;
  r=ghostty_terminal_get(t->terminal,GHOSTTY_TERMINAL_DATA_HEIGHT_PX,&height_px);if(r!=0)return r;
  frame->cell_width_px=frame->columns?width_px/frame->columns:0;
  frame->cell_height_px=frame->rows?height_px/frame->rows:0;
  memcpy(frame->foreground,&colors.foreground,3);
  memcpy(frame->background,&colors.background,3);
  GET(GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR,&t->rows);
  uint16_t y=0;
  uint32_t *graphemes=NULL; size_t capacity=0;
  uint8_t *uri=NULL; size_t uri_capacity=0;
  while (ghostty_render_state_row_iterator_next(t->rows)) {
    r=ghostty_render_state_row_get(t->rows,GHOSTTY_RENDER_STATE_ROW_DATA_CELLS,&t->cells);
    if(r!=0)break;
    GhosttyRow raw_row=0; bool wrapped=false,continuation=false;
    r=ghostty_render_state_row_get(t->rows,GHOSTTY_RENDER_STATE_ROW_DATA_RAW,&raw_row);if(r!=0)break;
    r=ghostty_row_get(raw_row,GHOSTTY_ROW_DATA_WRAP,&wrapped);if(r!=0)break;
    r=ghostty_row_get(raw_row,GHOSTTY_ROW_DATA_WRAP_CONTINUATION,&continuation);if(r!=0)break;
    uint16_t x=0;
    while (ghostty_render_state_row_cells_next(t->cells)) {
      uint32_t count=0;
      GhosttyStyle style={0};
      GhosttyColorRgb fg=colors.foreground,bg=colors.background;
      GhosttyCell raw=0; GhosttyCellWide wide=GHOSTTY_CELL_WIDE_NARROW;
#define CELL(key,out) do { r=ghostty_render_state_row_cells_get(t->cells,key,out); if(r!=0)goto done; } while(0)
      CELL(GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN,&count);
      CELL(GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE,&style);
      CELL(GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW,&raw);
      r=ghostty_cell_get(raw,GHOSTTY_CELL_DATA_WIDE,&wide); if(r!=0)goto done;
      // No explicit color is reported as INVALID_VALUE; retain resolved defaults.
      int fg_default = ghostty_render_state_row_cells_get(t->cells,GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR,&fg) != 0;
      int bg_default = ghostty_render_state_row_cells_get(t->cells,GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR,&bg) != 0;
      if(count>4096) { r=GHOSTTY_LIMIT_EXCEEDED; goto done; }
      if(count>capacity) {
        uint32_t *next=realloc(graphemes,count*sizeof(*graphemes));
        if(!next) { r=GHOSTTY_OUT_OF_MEMORY; goto done; }
        graphemes=next; capacity=count;
      }
      if(count) {
        GhosttyCodepointBuffer text={.ptr=graphemes,.cap=count};
        CELL(GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF,&text);
      }
      // Client-local row metadata occupies bits above the color-role fields.
      uint32_t row_flags=(1u<<29)|((uint32_t)wrapped<<27)|((uint32_t)continuation<<28);
      uint32_t flags=row_flags |
          ((style.flags&GHOSTTY_STYLE_FLAG_BOLD)?RP_CELL_BOLD:0) |
          ((style.flags&GHOSTTY_STYLE_FLAG_ITALIC)?RP_CELL_ITALIC:0) |
          ((style.flags&GHOSTTY_STYLE_FLAG_FAINT)?RP_CELL_FAINT:0) |
          ((style.flags&GHOSTTY_STYLE_FLAG_INVERSE)?RP_CELL_INVERSE:0) |
          ((style.flags&GHOSTTY_STYLE_FLAG_INVISIBLE)?RP_CELL_INVISIBLE:0) |
          ((style.flags&GHOSTTY_STYLE_FLAG_STRIKETHROUGH)?RP_CELL_STRIKETHROUGH:0) |
          (GHOSTTY_STYLE_UNDERLINE(style)!=GHOSTTY_SGR_UNDERLINE_NONE?RP_CELL_UNDERLINE:0) |
          ((uint32_t)fg_default<<7) | ((uint32_t)bg_default<<8);
      if (style.fg_color.tag == GHOSTTY_STYLE_COLOR_PALETTE)
        flags |= (1u<<9) | ((uint32_t)style.fg_color.value.palette<<11);
      GhosttyCellContentTag content_tag=GHOSTTY_CELL_CONTENT_CODEPOINT;
      ghostty_cell_get(raw,GHOSTTY_CELL_DATA_CONTENT_TAG,&content_tag);
      if (content_tag == GHOSTTY_CELL_CONTENT_BG_COLOR_PALETTE) {
        GhosttyColorPaletteIndex index=0;
        ghostty_cell_get(raw,GHOSTTY_CELL_DATA_COLOR_PALETTE,&index);
        flags |= (1u<<10) | ((uint32_t)index<<19);
      } else if (style.bg_color.tag == GHOSTTY_STYLE_COLOR_PALETTE) {
        flags |= (1u<<10) | ((uint32_t)style.bg_color.value.palette<<19);
      }
      uint8_t width=wide==GHOSTTY_CELL_WIDE_WIDE ? 2 :
          (wide==GHOSTTY_CELL_WIDE_SPACER_TAIL || wide==GHOSTTY_CELL_WIDE_SPACER_HEAD ? 0 : 1);
      size_t uri_len=0; bool has_link=false;
      r=ghostty_cell_get(raw,GHOSTTY_CELL_DATA_HAS_HYPERLINK,&has_link);if(r!=0)goto done;
      if(has_link && width>0) {
        GhosttyGridRef ref={0};
        GhosttyPoint point={.tag=GHOSTTY_POINT_TAG_VIEWPORT,.value.coordinate={.x=x,.y=y}};
        r=ghostty_terminal_grid_ref(t->terminal,point,&ref);if(r!=0)goto done;
        r=ghostty_grid_ref_hyperlink_uri(&ref,uri,uri_capacity,&uri_len);
        if(r==GHOSTTY_OUT_OF_SPACE && uri_len<=65536) {
          uint8_t *next=realloc(uri,uri_len);
          if(!next) {r=GHOSTTY_OUT_OF_MEMORY;goto done;}
          uri=next;uri_capacity=uri_len;
          r=ghostty_grid_ref_hyperlink_uri(&ref,uri,uri_capacity,&uri_len);
        }
        if(uri_len>65536) {uri_len=0;r=0;}
        if(r!=0)goto done;
      }
      callback(userdata,x++,y,graphemes,count,(const uint8_t *)&fg,(const uint8_t *)&bg,flags,width,uri,uri_len);
    }
    y++;
  }
done:
  free(graphemes);free(uri);
  if(r==0&&images)r=rp_images(t,images,userdata);
  if(r==0)r=ghostty_render_state_clean(t->render);
  return r;
}

int rp_hyperlink(RpTerminal *t, int col, int row, uint8_t *out, size_t capacity, size_t *len) {
  *len = 0;
  if (col < 0 || row < 0) return GHOSTTY_INVALID_VALUE;
  GhosttyGridRef ref = {0};
  GhosttyPoint point = {.tag = GHOSTTY_POINT_TAG_VIEWPORT};
  point.value.coordinate.x = (uint16_t)col;
  point.value.coordinate.y = (uint32_t)row;
  int r = ghostty_terminal_grid_ref(t->terminal, point, &ref);
  if (r != 0) return r;
  return ghostty_grid_ref_hyperlink_uri(&ref, out, capacity, len);
}

// Android KeyEvent key codes (android.view.KeyEvent) to the W3C-style keys libghostty-vt names.
static int android_key(int code, GhosttyKey *key) {
  if (code >= 29 && code <= 54) { *key = GHOSTTY_KEY_A + (code - 29); return 1; }       // KEYCODE_A..Z
  if (code >= 7 && code <= 16) { *key = GHOSTTY_KEY_DIGIT_0 + (code - 7); return 1; }   // KEYCODE_0..9
  if (code >= 131 && code <= 142) { *key = GHOSTTY_KEY_F1 + (code - 131); return 1; }   // KEYCODE_F1..F12
  switch (code) {
    case 66: *key = GHOSTTY_KEY_ENTER; return 1;
    case 160: *key = GHOSTTY_KEY_NUMPAD_ENTER; return 1;
    case 67: *key = GHOSTTY_KEY_BACKSPACE; return 1;
    case 112: *key = GHOSTTY_KEY_DELETE; return 1;
    case 61: *key = GHOSTTY_KEY_TAB; return 1;
    case 62: *key = GHOSTTY_KEY_SPACE; return 1;
    case 111: *key = GHOSTTY_KEY_ESCAPE; return 1;
    case 19: *key = GHOSTTY_KEY_ARROW_UP; return 1;
    case 20: *key = GHOSTTY_KEY_ARROW_DOWN; return 1;
    case 21: *key = GHOSTTY_KEY_ARROW_LEFT; return 1;
    case 22: *key = GHOSTTY_KEY_ARROW_RIGHT; return 1;
    case 92: *key = GHOSTTY_KEY_PAGE_UP; return 1;
    case 93: *key = GHOSTTY_KEY_PAGE_DOWN; return 1;
    case 122: *key = GHOSTTY_KEY_HOME; return 1;
    case 123: *key = GHOSTTY_KEY_END; return 1;
    case 124: *key = GHOSTTY_KEY_INSERT; return 1;
    case 55: *key = GHOSTTY_KEY_COMMA; return 1;
    case 56: *key = GHOSTTY_KEY_PERIOD; return 1;
    case 68: *key = GHOSTTY_KEY_BACKQUOTE; return 1;
    case 69: *key = GHOSTTY_KEY_MINUS; return 1;
    case 70: *key = GHOSTTY_KEY_EQUAL; return 1;
    case 71: *key = GHOSTTY_KEY_BRACKET_LEFT; return 1;
    case 72: *key = GHOSTTY_KEY_BRACKET_RIGHT; return 1;
    case 73: *key = GHOSTTY_KEY_BACKSLASH; return 1;
    case 74: *key = GHOSTTY_KEY_SEMICOLON; return 1;
    case 75: *key = GHOSTTY_KEY_QUOTE; return 1;
    case 76: *key = GHOSTTY_KEY_SLASH; return 1;
  }
  return 0;
}

int rp_key(RpTerminal *t, int android_keycode, int repeat, int android_meta,
           const char *utf8, size_t utf8_len, uint32_t unshifted_codepoint,
           uint8_t *out, size_t capacity, size_t *len) {
  *len = 0;
  GhosttyKey key;
  if (!android_key(android_keycode, &key)) return GHOSTTY_NO_VALUE;
  GhosttyKeyEncoder encoder = NULL;
  GhosttyKeyEvent event = NULL;
  int r = ghostty_key_encoder_new(NULL, &encoder);
  if (r == 0) r = ghostty_key_event_new(NULL, &event);
  if (r == 0) {
    GhosttyMods mods = 0;
    if (android_meta & 0x1) mods |= GHOSTTY_MODS_SHIFT;
    if (android_meta & 0x2) mods |= GHOSTTY_MODS_ALT;
    if (android_meta & 0x1000) mods |= GHOSTTY_MODS_CTRL;
    if (android_meta & 0x10000) mods |= GHOSTTY_MODS_SUPER;
    // Ghostty keeps macOS's Option for typing symbols unless told otherwise. A phone has no Option
    // key: Alt is Alt, and the unit tests that build this for macOS must see what Android sees.
    // It is set after the terminal's state, which resets it.
    GhosttyOptionAsAlt option_as_alt = GHOSTTY_OPTION_AS_ALT_TRUE;
    GhosttyString text = {.ptr = (const uint8_t *)utf8, .len = utf8_len};
    r = ghostty_key_encoder_set_from_terminal(encoder, t->terminal);
    if (r == 0) r = ghostty_key_encoder_set(encoder, GHOSTTY_KEY_ENCODER_OPT_MACOS_OPTION_AS_ALT, &option_as_alt);
    if (r == 0) r = ghostty_key_event_set_action(event, repeat ? GHOSTTY_KEY_ACTION_REPEAT : GHOSTTY_KEY_ACTION_PRESS);
    if (r == 0) r = ghostty_key_event_set_key(event, key);
    if (r == 0) r = ghostty_key_event_set_mods(event, mods);
    // The shift that made an uppercase letter or a symbol is part of the text, not of the chord.
    if (r == 0 && utf8_len && (mods & GHOSTTY_MODS_SHIFT)) r = ghostty_key_event_set_consumed_mods(event, GHOSTTY_MODS_SHIFT);
    if (r == 0) r = ghostty_key_event_set_utf8(event, utf8_len ? text : (GhosttyString){0});
    if (r == 0 && unshifted_codepoint >= 0x20 && unshifted_codepoint != 0x7f &&
        unshifted_codepoint <= 0x10ffff &&
        (unshifted_codepoint < 0xd800 || unshifted_codepoint > 0xdfff)) {
      r = ghostty_key_event_set_unshifted_codepoint(event, unshifted_codepoint);
    }
    if (r == 0) r = ghostty_key_encoder_encode(encoder, event, out, capacity, len);
  }
  ghostty_key_event_free(event);
  ghostty_key_encoder_free(encoder);
  return r;
}
