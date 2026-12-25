# RexPocket design system

Every colour, font size and corner radius on screen comes from
`app/src/main/java/me/leaver/rexpocket/ui/Theme.kt`.
A screen that needs a value the tokens do not have is a broken screen, not a special case.

Layout follows the platform: an 8 dp grid (4 dp for the gaps inside a component), a 16 dp page
margin, 48 dp touch targets for everything that can be tapped however small its plate is drawn,
56 dp one-line list rows and 64 dp two-line rows. Spacing inside a component is still written
where it is used.

## Material

One anchor hue (an iOS action blue) on grouped paper, in the two appearances the phone has. No
gradients, no glass, no glow. Surfaces are told apart by lightness, and a hairline is decoration,
never a control edge. The terminal is the paper you sit on; the tile is the one dark mark.

| Token | Light | Dark | Job |
| --- | --- | --- | --- |
| `bg` | `#F2F2F7` | `#0A0A0B` | the page |
| `surface` | `#FFFFFF` | `#161618` | a card, a sheet |
| `raised` | `#FFFFFF` | `#242427` | a floating pill or circle: the home's controls, the dock, the pane bar |
| `terminal` | `#FFFFFF` | `#0A0A0B` | the pane's own paper |
| `key` | `#E9E9EF` | `#232326` | a key, the round top-bar controls |
| `keyOn` | `#DCE7FB` | `#12345C` | an armed or open key |
| `line` | `#D9D9DE` | `#2C2C2E` | hairline between rows |
| `edge` | 6 % black | `#323236` | the rim of a floating control |
| `shadow` | 25 % black | none | the shadow under a floating control; at night `raised` and `edge` do its job |
| `ink` | `#1C1C1E` | `#F2F2F7` | titles, body, glyphs |
| `muted` | `#63636A` | `#98989F` | labels, secondary detail |
| `accent` | `#0A62E8` | `#0A84FF` | links, buttons, the live dot, a held pane |
| `onAccent` | `#FFFFFF` | `#FFFFFF` | text on `accent` |
| `ok` | `#137A3D` | `#30D158` | online, running, a direct path |
| `amber` | `#9A6300` | `#FFD60A` | waiting, a relay, a warning |
| `danger` | `#C7162B` | `#FF453A` | failure, removal, a Stop key |
| `badge` | `#E9E9EF` | `#2C2C2E` | the terminal tile |
| `badgeInk` | `#137A3D` | `#30D158` | the prompt on the tile |
| `tile` | `#F2F0EB` | `#E9E7E2` | the plate behind a program's mark |
| `tileInk` | `#1C1C1E` | `#1C1C1E` | a program's mark |

Contrast, light then dark, on `surface`/`bg`: ink 17.0/15.3 and 15.9/18.9, muted 6.1/5.5 and
6.6/6.9, accent 5.4/4.8 and 5.6/6.4, ok 5.4/4.9 and 8.4/9.9, amber 5.1/4.5 and 13.4/15.9, danger
5.9/5.3 and 5.1/5.6. The tile's glyph is 4.5/6.9 on `badge`.

The Material theme under the app carries the same colours, so the platform's own pieces - the press
ripple, dialogs, menus - are drawn in them.

## Type

Five sizes, five jobs, nothing else, on the platform's type steps: display 28 (an empty screen),
title 20 (a host, a sheet title), body 16 (a row's title), subhead 14 (a session's group label, a
key, a pane chip), label 13 (details; leading 18). Monospace is for paths, figures, a pane's number
and a chord key such as `C-c` - never for a label, a control or a heading.

## Icons

Every mark is a Material Symbols Rounded vector in `res/drawable` (`ic_*.xml`, Apache 2.0): one
grid, one weight, one corner, so a back arrow, a chevron and a keyboard read as one family. An icon
is 24 dp in a 48 dp target, 20 dp on a key. The only drawn mark is the terminal tile's prompt,
which has no symbol. Each icon control speaks its action; a toggle also speaks its state.

The launcher icon is 袖里乾坤 from *Journey to the West*: a wide sleeve whose cuff holds a whole
world - a moonlit night over two ranges of hills - the way the phone carries a desk's sessions.
It is an adaptive icon of three vector layers in `res/drawable`: a night-sky background, the sleeve,
and a one-tint monochrome layer for themed icons. The cuff, the part that has to read, sits inside
the 66 dp safe circle; the arm runs off the left edge, as a sleeve does. Silk `#FBF5E8`, cinnabar
`#C0392B` on the cuff, gilt `#D9B46A`, sky `#0A1027` - the icon's own palette, not the screens'.

## The window

The layout follows the window, not the device: a phone, a tablet, a foldable and a window on a desk
take the same two classes from the platform, at 600 dp and 840 dp of width and 480 dp of height.
Nothing is locked to an orientation, and a window resized across either line is laid out again where
it lands.

- **One column.** The list, and the pane over it when one is open. Where the window is wider than
  560 dp the list is held to that and centred, so a host's row and its tabs do not stretch across
  the window. An open pane keeps the whole width, its dock held to 720 dp in the middle - one
  hand's reach - rather than spread over the bottom edge.
- **Two panes.** At 840 dp of width and taller than a phone held sideways, the list stays beside the
  open pane - two fifths of the window, between 320 and 420 dp - so a session or a tab is switched
  without leaving the terminal it was showing. The tab on the right carries a `keyOn` plate and is
  announced as selected. With nothing open, the pane side says so and waits for a pick. While a pane
  is open, a round sidebar toggle sits pinned at the top-left of the window (inside the sidebar's
  header while open, and staying in place at the terminal's top-left when collapsed) to hide and
  restore the list (persisted across launches, and also available in the command palette); the PTY
  grid stays frozen during the slide animation and resizes once settled. Pressing Back with the
  sidebar hidden restores the sidebar first; pressing Back with the sidebar visible closes the pane,
  leaving the list and its connection as they were. A phone on its side is wide enough by the width
  class but has no height for two panes, so it keeps the one column.
- A sheet and a dialog keep the widths the platform gives them (a bottom sheet 640 dp, a dialog
  560 dp), so they read the same on every window.
- What the person was looking at outlives the window being laid out again: the search and its query,
  the folds of the list, and the activity filter are kept as saveable state.

## The home

There is no second screen between a host, its sessions and their tabs.

Two keylines carry the whole list: 16 dp in from the card's edge for marks (the host's monitor, a
session's name, a tab's tile) and 64 dp for every title. Trailing controls are 48 dp slots flush
with the right edge, so a host's menu, a session's plus and fold, and a tab's chevron share one
centre line.

- A host is a 64 dp section line: a 24 dp monitor, its name at title size with the connection's
  dot, and a line that says what it is doing and how many sessions it has. The line folds the
  section, or reconnects a manually disconnected host; the vertical `more` opens its menu.
- A session is a quiet group label under the host: its name in
  `muted` subhead, a blue dot while something in it works, its tab count or *Cached*, then a
  `add_circle` that makes a tab and the fold, a chevron that turns from down to right. A session
  whose tabs are not loaded opens (and loads) instead of folding.
- Its tabs are one card of 64 dp rows: the 36 dp program tile of its focused pane - badged with a
  ringed blue dot while a pane in it works - the tab's name, its pane count and what a working pane
  is doing, and a chevron; hairlines from the title's keyline. Tapping a tab attaches the session
  and shows that tab.
- A tab someone named keeps its name. Generated labels use a program's title (`π - rexpocket`)
  or its name. Shell tabs show the working directory alongside the shell name when available.
  Long paths keep their last directory visible, and the list uses the tab's position when a
  title and directory are both unavailable.
- The page starts at the top with the list; there is no large title. Opening a tab keeps the
  connection when you come back, so the live tabs are still there.
- Two floating controls, 56 dp high on the page margin: a bottom-left pill with
  settings and the eye, and a bottom-right search circle. The eye keeps only the sessions and tabs
  with activity right now - a pane whose program is working or waiting, from Rex's program status;
  while it is on, the eye is filled and sits on an `keyOn` plate. Search opens the platform's search
  bar at the top - a 56 dp pill with back and clear - and Back closes it first.
- All saved hosts are monitored by default; each keeps its own control connection and session state.
  A manually disconnected host shows cached sessions until reconnected. Selecting a terminal does not
  disconnect other hosts; only the displayed terminal has a data stream and may own its pane. The first run has one card: no hosts, the `rex server` line, and **Add host**.

## The session screen

Three floating layers, no bars:

The whole screen is the terminal's paper; nothing sits on a band of a second grey.

1. **The top bar.** 64 dp: a 40 dp round back arrow on a `key` plate, then one title block - the
   36 dp program tile of the shown pane (a ringed accent dot while the desk holds the pane), the
   tab's title or working directory, and the session below it with its state dot and chevron.
   The vertical `more` is on a matching plate, and the holder chip beside it is Release / Take over.
   The title block opens the session's tabs and panes, with the session list at its top. Its menu
   holds grouped cards of rows with icons and no caption over any of them - the pane's actions, the
   tab's, and Settings at the bottom; session-level rename and end actions live in the session
   grid's menu and the command palette. A row whose action has a key on the bar is left out
   while the bar is there; a hardware keyboard takes the bar away, and then Command palette, Paste
   and Attach are in the menu.
2. **The pane.** Full width, 10 dp of inset for its text. On a split the pane bar floats under it:
   one pill, a 48 dp segment per pane with its 24 dp program tile and name, the one on screen on a
   `keyOn` plate in `accent`. Tap a segment or swipe the pane left and right.
3. **The dock.** One floating pill - keyboard, Return, keys (the command mark), attach (the
   paperclip) - and a 56 dp circle that makes a tab, both on `raised`, above the IME and the
   navigation bar. The keyboard button
   shows the platform's keyboard-hide mark while the IME is up. The key pad opens from the keys button into
   the row above the pill, ordered by how often a thumb wants each key: `esc`, `C-c` (red while
   the program works or waits, never renamed), the four arrows, Tab, `shift`, `ctrl`, `alt`,
   paste, `/`, copy. Return lives only on the pill. 44 dp keys, symbols where the platform has one,
   chords in monospace. The arrows repeat while held. A modifier is on for the next key on a
   `keyOn` plate in `accent`, and held on an `accent` plate; it also applies to a character from
   the phone keyboard and to Return. Holding `ctrl` raises a 3 x 3 grid of chords on `raised` over
   it; sliding lights one in `accent` and lifting sends it, lifting off the grid sends nothing.
   The attach key opens the platform's file picker; while a file is on its way, one pill above the
   dock says what it is doing, how far it got and the one control that fits - Cancel while it runs,
   Retry after a failure, Dismiss when it is done or unconfirmed. A sent file turns green and goes
   by itself; an unconfirmed one stays until dismissed, because Rex may already have the file.
4. **The keyboard.** It takes no room from the terminal. Opening it slides the pane up only as
   far as needed to keep its lowest row of content above the keyboard - never more than the
   keyboard's own height, and nothing at all while it is closed - and lifts the dock, the pane
   strip and the upload pill over the pane. Content is the lowest of the cursor row, visible Kitty
   images and the last row with visible cells, so a fresh shell near the top stays put instead of
   sliding off screen while a full-screen program (`pi`, `htop`) that hides the terminal's cursor
   and draws down to the bottom still shifts by the full keyboard height.
   The grid the program was given does not change, so nothing redraws or reflows for a keyboard
   coming and going, and no resize is sent. A keyboard on the desk - a tablet's cover, one
   over Bluetooth or USB - takes the dock away, since it has every key the bar offers, and the pane
   keeps the focus itself so its keys reach the program without a tap; Paste and Attach stay in the
   menu, because a chord reaches the program and never the phone's clipboard. The dock comes back
   when the settings ask for it.
5. **A link.** A long press on a link in the pane opens a sheet titled with it: Open, Copy, Share.
   Only an http or https link can be opened or shared.

## Adding a host and the scanner

Add host is the typed form first - name, address, the line saying how the app will connect - then a
hairline with "or" and one **secondary button**: the `key` plate, an `accent` label and the scan mark,
52 dp, the primary button's shape. Typing and scanning fill the same address field, so the scan
follows the form; nothing is saved until Save.

Pair via QR Code is a full-screen layer, not a bar over the list:

- The camera, dimmed the same way in both appearances (a camera needs a dark surround whatever the
  page is), with a square window and four rounded corners in `onAccent`. The corners turn `ok` when a
  code is read and `danger` for a code that is not a server address.
- A `surface` card at the foot, 24 dp top corners, carries the title, what to scan, and that the phone
  must use the same Tailscale network. A missing camera, a refused permission or a camera that did
  not start is said there, with Open Settings as a secondary button.
- A round close on `raised`, top left, as the session sheet has.
- The window is laid out for the whole screen: a full-screen dialog calls `DialogEdgeToEdge()`.

## Rules the screens follow

- One action colour. Blue means "this does something": a session's dot, the search circle's glyph,
  Release / Take over, the live bar. Red is only removal and failure.
- The home is the navigation, down to the tab. There is no separate session picker, and the
  terminal's back button returns to the home with the connection kept.
- The eye means activity, not folding: it keeps the panes that are working or waiting, and nothing
  else. A blue dot on a tab is that same activity.
- The terminal keeps the screen. Its chrome is round and floating, and the dock is one pill and one
  circle. Keys are asked for, not parked on screen.
- The control is a state, in the menu: Release while this phone holds the pane, Take over once the
  desk does; the tile's dot says the same thing without a word. A release belongs to the pane and
  survives tab and session switches.
- The phone has its own place in a session. Rex's active tab and focus are the desk's: the phone
  never moves them, and does not follow them either. It holds only the pane it shows.
- Marks come from one set, the platform's: no font glyph stands in for an icon, and no two icons
  are drawn by hand to different weights.
- Shells and panes without a reported program use the terminal tile in the current appearance.
  A program the app knows - pi, Claude, Codex, Gemini, Cursor, opencode, Copilot, Vim, Emacs,
  Docker, Node, Python, Git, ssh, top - is its mark on the light `tile` plate, drawn on a 24-unit
  grid at one stroke weight, with at most one colour of its own. Anything else is its initial.
  The marks are the app's drawings, never a product's logo. The name comes from what the program
  reports, else from the foreground process's start name (`pi`, not `node`).
- Everything tappable is at least 48 dp, and says what it does to a screen reader.
- Typing is the pane's. There is no composer: a tap raises the keyboard, the dock's `Enter` sends
  Enter, the key pad sends the rest.
- A status colour is the state's: green online/running, amber waiting/relaying, red failed. It never
  repeats what the line already says.
- The appearance follows the phone by default. Settings → General → Design also offers Light
  and Dark. The terminal, the dock, the sheets and the system bars switch together.
- One primary action per screen, in `accent`; a list row is one card; a sheet is grouped cards of
  56 dp rows on the paper with a 24 dp top corner and a drag handle. A group's rows all have icons
  or none do, and its hairlines start where its labels do. The current item carries a check.
- Motion is the platform's: the sheets, the press ripple, and the fold's chevron turning.

## Not applicable (web-only gates)

`overflow-x`, `vh`/`dvh`, `prefers-reduced-motion` media queries, `:focus-visible` CSS, font files,
image slots and the node/sloplint sweep are web concerns. The Android equivalents are: no horizontal
overflow (Compose clips), no bespoke motion to reduce, focus and press feedback from Compose's
indication, and the system font stack.
