# Echo Interface Design

Echo uses a compact, neutral operational interface built for clarity and restraint. The interface keeps existing workflows and behavior intact while making dense HTTP and JMS data easier to scan.

## Visual system

- Surfaces use black, white, and neutral gray with crisp one-pixel borders and minimal shadow.
- The accent color (teal by default, blue by configuration) is reserved for primary actions, selected states, links, and keyboard focus.
- Green, amber, and red communicate operational meaning only; they are not decorative accents.
- Corners remain modest and follow the scale below. Controls should feel precise rather than soft or oversized.
- Light and dark themes keep the same hierarchy and component geometry.

The shared theme tokens live in `src/main/resources/static/theme.css`. Page and component styling live in `src/main/resources/static/style.css`. New UI should use those tokens instead of introducing one-off colors.

## Style scale

These values are the whole vocabulary. Pick by role, never by eye, and never write a raw size in `style.css` or `console.css`. `src/test/js/ui-style-scale.test.cjs` fails on anything else. The Signal Rack (`.rf…`) is an illustration with its own drawing and is exempt.

### Corners

| Token | Value | Use for |
| --- | --- | --- |
| `--radius-mark` | 2px | Chart bars, legend keys, search hits |
| `--radius-tag` | 4px | Badges, chips, keyboard hints, inline code |
| `--radius-control` | 6px | Buttons, inputs, selects, choice groups, navigation items |
| `--radius-block` / `--radius-panel` | 8px | Cards, tables, menus, notices, code viewers |
| `--radius-surface` | 12px | Dialogs, drawers, the account menu, the sign-in card |
| `--radius-full` | 999px | Switches, dots, count badges |

A shape inside another shape uses the outer radius minus the gap between them, so both curves share a center. A child is never rounder than its parent.

### Text

| Token | Value | Use for |
| --- | --- | --- |
| `--font-2xs` | 11px | Section labels, keyboard hints, status lines |
| `--font-xs` | 12px | Table headers, field labels, badges, metadata |
| `--font-sm` | 13px | Table rows, buttons, help text, code |
| `--font-base` | 14px | Inputs, navigation, card titles |
| `--font-title` | 16px | Dialog and drawer titles |
| `--font-lg` | 22px | Page titles |
| `--font-display` | 28px | The icon in an empty state |

Paths, queue names, and ids use the monospace face wherever they appear, including titles.

### Choosing one of several

- A choice that always has an answer (theme, protocol, response type, view) uses one look: a soft gray track with 2px of padding, and a tinted, outlined selected item. Text weight stays the same when the selection moves, so nothing shifts.
- A filter that can be empty uses outlined buttons on the card surface, so an unused filter does not look disabled.
- A choice next to an input takes the input's height. Elsewhere it is one step shorter.

### Alignment

- A dialog title, its fields, and its footer actions share one left and one right edge.
- Content keeps the same distance from the left and the right side of its container: 24px in pages and dialogs, 20px in drawers, 12px in list cards.
- A lane reserved for a scrollbar counts as part of the end padding, never on top of it. Subtract `--scrollbar-gutter` (thin bars in lists and the rule editor, measured by `ui-boot.js`) or `--scrollbar-size` (default bars).
- A borderless icon button at the end of a row is aligned by its glyph, not by its invisible frame.
- Everything on one row (titles, hints, keycaps, controls) shares one center line, within 1px.
- A menu lines up with the right edge of the button that opened it and never touches the screen edge.
- Text of different sizes on one line shares a baseline, not a center line.
- Two surfaces that meet draw one divider, not two.
- Clickable targets are at least 24px in both directions.
- Moving between pages does not move the navigation.

Check a changed screen by measuring it, not by eye: outline every component, draw the shared left and right edges and the center axis over a screenshot, and compare the distances on both sides. Take the screenshot with real scrollbars, because headless browsers hide them.

### Motion

- Hover, press, and menus: `--motion-fast` (120ms). Dialogs: `--motion-base` (180ms). Drawers, which travel furthest: `--motion-slow` (240ms).
- Appearing uses `--ease-standard`. Menus, dialogs, and toasts leave with `--ease-exit`, and dialogs leave faster than they arrive. Name the properties that change; never use `transition: all`.
- Motion explains where something came from or went. Filtering, sorting, and page switches show their result at once. Reduced-motion settings turn it off.

### Where the rules come from

The scale adapts published guidance from products with the same dense, tool-like screens:

- Corner sizes by role: [Atlassian radius](https://atlassian.design/foundations/radius)
- Nested corners, deliberate alignment, 24px targets, no `transition: all`: [Vercel design guidelines](https://vercel.com/design/guidelines)
- Density levels and 4px spacing steps: [AWS Cloudscape](https://cloudscape.design/foundation/visual-foundation/content-density/)
- Short, purposeful motion for productive tasks: [IBM Carbon motion](https://carbondesignsystem.com/elements/motion/overview/)
- Fixed control sizes and a short radius scale: [GitHub Primer](https://primer.style/product/primitives/size/)
- Quieter chrome so content leads: [Linear redesign](https://linear.app/now/how-we-redesigned-the-linear-ui)

## Layout and density

- The left sidebar provides stable workspace navigation on desktop and collapses on narrow screens.
- Page headers keep the title, record count, and primary actions visible without competing cards.
- Filters form one compact toolbar; related choices are grouped and search receives the remaining width.
- Tables are the primary workspace surface. Rows prioritize identifiers, protocol, endpoint, state, and actions in that order.
- At narrower widths, secondary columns disappear before core actions or record identity.
- Editors use a split workbench so matching criteria and response behavior remain visible together.

## Components

- Buttons use neutral borders by default; only the main action uses a filled accent treatment.
- Selected navigation items and rows retain their selected background on hover.
- Inputs, selects, and editors share the same border, background, and focus treatment.
- Modals have clear header, content, and footer separation and must remain usable at 1024px and below.
- Empty states explain what will appear and what causes it, without decorative illustration.
- Code, JSON, and XML use a dedicated neutral code surface and monospace text.

## Settings information architecture

- Keep five local tabs: Overview, Resource Monitoring, Forward Connections, Data & Backups, and Service Configuration.
- Overview is a compact snapshot summary, not a health dashboard. Resource details separate current usage, lifetime counters, and configured limits/timestamps.
- Retain collection availability and stale states; unavailable values must never appear as zero. Do not imply that cleanup counters measure broker inventory or that a backup proves successful restore.
- HTTP and JMS targets use one shared table with source, destination, default role, last explicit test, and actions. At narrow widths, stack these fields instead of hiding operational actions or outcomes.
- Keep backup actions separate from collapsed destructive maintenance. Long connection strings belong in a disclosure, not the primary summary.
- Switching tabs or opening details must not refresh resources. Keep one monitoring instance and preserve manual refresh, retry, timeout, and permission-loss behavior.

## Accessibility and behavior

- Every interactive control must remain keyboard reachable and display a solid focus ring.
- Text and action colors must maintain readable contrast in both themes.
- Icons supplement labels; they do not replace meaning unless an accessible name is present.
- Loading, error, paused, delayed, and recovery states must be stated in text as well as color.
- Visual changes must not alter API calls, validation, field order, defaults, shortcuts, or save behavior.

## Review checklist

Before merging a UI change, verify the affected flow in light and dark themes, at 1440x900 and a narrow viewport, with long identifiers and long XML or JSON content. Run the frontend contract tests and confirm that no external CDN or new frontend framework was introduced.
