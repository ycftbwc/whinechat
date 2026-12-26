# WhineChat Design System: "Constellation"

People and interests are connected points of light. The interest graph is the single expressive element; everything surrounding it is calm, legible, and plain.

## 1. Color Tokens (No Dynamic Color)

| Role | Light | Dark | Notes |
|---|---|---|---|
| Background | `#F4F6FA` | `#101826` | App canvas |
| Surface | `#FFFFFF` | `#1A2435` | Cards, sheets, bottom bar |
| Surface Variant | `#E8ECF4` | `#243146` | Subtle wells, chips, inputs |
| On Surface (Primary Text) | `#16202E` | `#E8EDF5` | >= 12:1 contrast |
| On Surface Variant (Secondary) | `#526075` | `#A6B2C6` | >= 5.5:1 contrast |
| Primary | `#2F4BD8` | `#9AACFF` | Primary actions, active nav |
| On Primary | `#FFFFFF` | `#101826` | Explicit contrast lock |
| Highlight (Shared Interest) | `#F2A900` | `#FFC247` | **Fills only**, always paired with dark text (`#16202E` / `#101826`) |
| On Highlight | `#16202E` | `#101826` | Dark ink guaranteed |
| Error | `#B3261E` | `#FFB4AB` | Errors, destructive actions |
| On Error | `#FFFFFF` | `#3B0A07` | Explicit contrast lock |
| Outline | `#CBD3E1` | `#34435C` | Hairline dividers |

Explicit `LocalContentColor` and explicit `contentColor` parameters are supplied on every custom card, sheet, chip, and scaffold so dark mode never renders unreadable dark text.

## 2. Typography

- **Display / Titles:** `Bricolage Grotesque` (bundled OFL-1.1 TTF, Noto/SansSerif fallback for non-Latin scripts).
- **Body / UI:** `Source Sans 3` (bundled OFL-1.1 TTF, Noto/SansSerif fallback for non-Latin scripts).
- **Sizes:** strictly `28 / 22 / 18 / 16 / 14 sp` (`12 sp` minimum floor for metadata labels; nothing below `12 sp`).
- **Sentence case** everywhere. No all-caps labels.

## 3. Spacing, Shape & Elevation

- **Spacing grid (4 dp):** `4, 8, 12, 16, 24, 32 dp`. Screen horizontal margin: `16 dp`.
- **Corner radii:** `8 dp` text fields, `16 dp` cards/bottom sheets, `CircleShape` (`50%`) chips and pills.
- **Touch targets:** minimum `48 x 48 dp` for every interactive element.
- **Icons:** Single family — Material Symbols Rounded vector drawables (`ImageVector` in `ConstellationIcons`). No emoji used as UI icons.
- **Avoid:** Decorative gradients, uniform boxed-card grids, all-caps headings, idle decorative animation.
- **Motion:** Action-driven only, `150–300 ms`, respects system reduced-motion setting (`ANIMATOR_DURATION_SCALE == 0`).

## 4. Navigation Map (Max 2 Levels Deep)

```text
Onboarding (first run only, 4 steps, or "Dedicated Node")
  Step 1: Name & password (required)
  Step 2: Optional avatar & recovery phrase/backup
  Step 3: Quick interest tags (optional)
  Step 4: Helper mesh plain-language disclosure

Main Shell (Bottom Navigation — 4 destinations)
├── Discover
│   ├── Graph View / List View toggle (accessible equivalent)
│   ├── Peer Detail Bottom Sheet -> Request chat / Message / Invite to group / Safety
│   └── Group Creation Sheet (selected people or tag)
├── Chats
│   ├── Chat Requests section (Accept / Decline)
│   ├── 1:1 & Group Conversation Threads
│   └── Conversation Screen (delivery icon + plain words on tap)
├── Me
│   ├── Profile, Live Status (per-item visibility), Coarse Location
│   ├── Tags, "Write about yourself", Swipe Cards, Related Tags
│   ├── Data We Read (per-signal opt-in toggles)
│   └── Settings (level 2)
│       ├── Safety & Ghost Mode, Blocklists
│       ├── Linked Devices & Offline QR Pairing
│       ├── 2FA (TOTP) & App Lock
│       ├── Backup & Recovery
│       ├── Instance Lists (add/remove/import/export)
│       ├── Share This App (APK local HTTP/QR/BT/Wi-Fi)
│       ├── Full Node / Dedicated Node Setup
│       └── Data Caps & About
└── Network
    ├── One-sentence plain status
    ├── Mesh Presence Slider (Off / Minimal / Default / Mesh Plus)
    ├── "What my phone is doing for the network" counters
    ├── Network Health & Full Node option (when qualifying)
    └── Collapsible "Technical details" (DHT/relay/NAT live ONLY here)
```

## 5. Wireframes & Screen States

Every screen implements designed **Loaded**, **Empty** (with 1 next action), **Loading**, **Offline**, and **Error** states.

### Discover
```text
+-----------------------------------+
| Discover             [Graph|List] |
| [Search interests or people...  ] |
| (Shared) (Nearby) (Tag) (Trending)|
|                                   |
|     * You --- (Indie) --- * Ali   |
|            \             /        |
|             (Cycling) --*         |
|                                   |
| [Make group]                      |
+-----------------------------------+
| Discover | Chats | Me | Network   |
+-----------------------------------+
```
Empty state (cold start, release build): explains zero nearby peers honestly without fake profiles; offers one primary action ("Add more interests" or "Invite a friend").

### Chats
```text
+-----------------------------------+
| Chats                   [+ Group] |
| Requests (1)                      |
|  Sam#K4P2   Both like Cycling     |
|  [Decline]  [Accept]              |
| Messages                          |
|  Maya#Q9L1  See you Saturday      |
|             Stored in mailbox     |
+-----------------------------------+
```

### Me
```text
+-----------------------------------+
| Me                     [Settings] |
| (M) Deniz#7F2A   [Public]         |
| Listening: ...   [Friends only]   |
| Area: Coarse city [Nearby only]   |
|                                   |
| Write about yourself              |
| [Coffee, night cycling, sci-fi  ] |
| Suggested: (Coffee +) (Cycling +) |
|                                   |
| Quick picks: [ Do you like...? ]  |
| Data we read ->                   |
+-----------------------------------+
```

### Network
```text
+-----------------------------------+
| Network                           |
| Connected directly and helping    |
| nearby phones find each other.    |
|                                   |
| Mesh presence                     |
| [Off | Minimal | Default | Plus]  |
| Nearby peers: 0   Carried: 0      |
| Data today: 0 KB  Battery: <0.1%  |
|                                   |
| Network health ->                 |
| Full node status ->               |
| v Technical details               |
+-----------------------------------+
```

## 6. Accessibility & Visual Review Matrix

- 48 dp min touch targets, TalkBack content descriptions, WCAG AA contrast.
- Color is never the sole signal (shared edges pair gold highlight with thicker stroke and badge icons; delivery states pair icons with text on tap).
- Roborazzi CI screenshot suite renders every screen in:
  1. Light theme (`412x915 dp`)
  2. Dark theme (`412x915 dp`)
  3. Small phone (`360x640 dp`)
  4. 200% font scale (`fontScale = 2.0f`)
  5. Right-to-left (`LayoutDirection.Rtl`)
