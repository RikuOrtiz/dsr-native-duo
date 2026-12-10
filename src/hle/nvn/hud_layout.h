#pragma once
// The player's HUD layout (settings.txt hud_pos_tl / _tr / _bl / _br / _bc, edited from the settings menu's
// "Edit HUD"): each zone of the game's HUD can be moved and resized, like the touch controls.
//
// The game lays its HUD out for a 1280x720 screen. A 2D HUD draw belongs to the zone its vertices' centre falls in:
//   tl  top left      (life / stamina bars)       pivot: the top left corner
//   tr  top right                                 pivot: the top right corner
//   bl  bottom left   (equipped items)            pivot: the bottom left corner
//   br  bottom right  (souls)                     pivot: the bottom right corner
//   bc  bottom centre (boss bar)                  pivot: the bottom centre
// A zone's value is `dx,dy,size`: dx / dy = how far it moved from where the game puts it, in 1280x720 layout
// units (positive = right / down); size = 1 as the game draws it. The zone grows and shrinks around its pivot, so a
// bigger corner zone stays in its corner. Draws that fall in no zone (centre of the screen: prompts, messages,
// menus) stay where the game puts them.
//
// Written by the settings code (any thread), read by the renderer for every HUD draw: plain atomics, no locks.

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace dsr::hud {

constexpr int kGroups = 5;
constexpr float kSizeMin = 0.5f, kSizeMax = 2.0f;

struct GroupDef {
    const char* key;  // settings.txt: hud_pos_<key>
    float px, py;     // pivot, in 1280x720 layout units
};
inline constexpr GroupDef kDefs[kGroups] = {
    {"tl", 0.0f, 0.0f}, {"tr", 1280.0f, 0.0f}, {"bl", 0.0f, 720.0f}, {"br", 1280.0f, 720.0f}, {"bc", 640.0f, 720.0f},
};

/** The zone a point of the 1280x720 layout is in, or -1 (not a zone the player can move). */
inline int GroupAt(float cx, float cy) {
    if (cy < 240.0f) return cx < 640.0f ? 0 : 1;
    if (cy >= 580.0f && cx >= 427.0f && cx < 853.0f) return 4;  // before the corners: the boss bar's strip
    if (cy >= 400.0f) {
        if (cx < 427.0f) return 2;
        if (cx >= 853.0f) return 3;
    }
    return -1;
}

struct Rect {
    float x0, y0, x1, y1;
};
/** The rectangle of each zone in the 1280x720 layout (the same areas GroupAt tests the centre against). */
inline constexpr Rect kZoneRects[kGroups] = {
    {0.0f, 0.0f, 640.0f, 240.0f},     {640.0f, 0.0f, 1280.0f, 240.0f},    {0.0f, 400.0f, 427.0f, 720.0f},
    {853.0f, 400.0f, 1280.0f, 720.0f}, {427.0f, 580.0f, 853.0f, 720.0f},
};

/** Which zone a draw's box belongs to. GroupAt on the centre alone leaves letters behind: a text line whose centre
 *  falls just outside the zone (a boss name above its bar, a number beside an item, a glyph on a zone's edge) is not
 *  moved with the icon it belongs to. So when the centre is in no zone: the zone holding most of the box (at least
 *  half of it) takes it, and then the zone whose learned extent (the union of the boxes the centre test put in it)
 *  the box sits against. Used from the render thread only (the learned extents are plain floats). */
class ZoneMap {
public:
    static constexpr float kNear = 16.0f;       // how far outside a zone's learned extent a small box still joins it
    static constexpr float kNearMaxW = 420.0f;  // only text-sized boxes join by nearness (not fades or panels)
    static constexpr float kNearMaxH = 90.0f;

    /** `why` (optional) tells how the zone was found: 0 centre, 1 overlap, 2 nearness; -1 for no zone. */
    int Classify(float x0, float x1, float y0, float y1, int* why = nullptr) const {
        if (why) *why = -1;
        const int g = GroupAt((x0 + x1) * 0.5f, (y0 + y1) * 0.5f);
        if (g >= 0) {
            if (why) *why = 0;
            return g;
        }
        // Boxes with no width / height (a glyph's edge, a line) count as 1 unit thick.
        const float bx0 = x0, bx1 = std::max(x1, x0 + 1.0f), by0 = y0, by1 = std::max(y1, y0 + 1.0f);
        const float area = (bx1 - bx0) * (by1 - by0);
        int best = -1;
        float best_area = 0.0f;
        for (int i = 0; i < kGroups; i++) {
            const Rect& r = kZoneRects[i];
            const float w = std::min(bx1, r.x1) - std::max(bx0, r.x0), h = std::min(by1, r.y1) - std::max(by0, r.y0);
            if (w <= 0.0f || h <= 0.0f) continue;
            if (w * h > best_area) {
                best_area = w * h;
                best = i;
            }
        }
        if (best >= 0 && best_area * 2.0f >= area) {
            if (why) *why = 1;
            return best;
        }
        if (bx1 - bx0 > kNearMaxW || by1 - by0 > kNearMaxH) return -1;
        const float cx = (bx0 + bx1) * 0.5f, cy = (by0 + by1) * 0.5f;
        int near_g = -1;
        float near_d = 1e30f;
        for (int i = 0; i < kGroups; i++) {
            if (!ok_[i]) continue;
            const Rect& e = ext_[i];
            const float dx = std::max(std::max(e.x0 - cx, cx - e.x1), 0.0f);
            const float dy = std::max(std::max(e.y0 - cy, cy - e.y1), 0.0f);
            if (dx > kNear || dy > kNear) continue;
            const float d = dx * dx + dy * dy;
            if (d < near_d) {
                near_d = d;
                near_g = i;
            }
        }
        if (near_g >= 0 && why) *why = 2;
        return near_g;
    }
    /** Remembers a box the centre test put in zone g. */
    void Learn(int g, float x0, float x1, float y0, float y1) {
        if (g < 0 || g >= kGroups || x1 - x0 > kNearMaxW * 3.0f || y1 - y0 > 400.0f) return;
        Rect& e = ext_[g];
        if (!ok_[g]) {
            e = {x0, y0, x1, y1};
            ok_[g] = true;
            return;
        }
        e.x0 = std::min(e.x0, x0);
        e.y0 = std::min(e.y0, y0);
        e.x1 = std::max(e.x1, x1);
        e.y1 = std::max(e.y1, y1);
    }
    void Reset() {
        for (bool& b : ok_) b = false;
    }

private:
    Rect ext_[kGroups] = {};
    bool ok_[kGroups] = {};
};

struct Xf {
    float dx, dy, size;
};

namespace detail {
struct State {
    std::atomic<float> dx[kGroups], dy[kGroups], size[kGroups];
    std::atomic<bool> active{false};  // any zone differs from the game's layout
    State() {
        for (int i = 0; i < kGroups; i++) {
            dx[i].store(0.0f);
            dy[i].store(0.0f);
            size[i].store(1.0f);
        }
    }
};
inline State& S() {
    static State s;
    return s;
}
inline void Refresh() {
    State& s = S();
    bool any = false;
    for (int i = 0; i < kGroups; i++)
        any |= std::fabs(s.dx[i].load()) > 0.01f || std::fabs(s.dy[i].load()) > 0.01f ||
               std::fabs(s.size[i].load() - 1.0f) > 0.001f;
    s.active.store(any);
}
}  // namespace detail

/** Whether any zone has been moved or resized (the renderer skips the HUD work while none has). */
inline bool Active() { return detail::S().active.load(std::memory_order_relaxed); }

inline Xf Get(int g) {
    detail::State& s = detail::S();
    return {s.dx[g].load(std::memory_order_relaxed), s.dy[g].load(std::memory_order_relaxed),
            s.size[g].load(std::memory_order_relaxed)};
}

/** Sets one zone from its settings.txt text ("dx,dy,size"; empty = the game's own layout). False if the key or the
 *  text is not understood (the zone is left as it was). `key` is the part after hud_pos_. */
inline bool Set(const char* key, const char* value) {
    int g = -1;
    for (int i = 0; i < kGroups; i++)
        if (!strcmp(key, kDefs[i].key)) g = i;
    if (g < 0) return false;
    float dx = 0.0f, dy = 0.0f, size = 1.0f;
    if (value && *value) {
        if (sscanf(value, "%f,%f,%f", &dx, &dy, &size) < 2) return false;  // the size may be left out
        if (!std::isfinite(dx) || !std::isfinite(dy) || !std::isfinite(size)) return false;
    }
    detail::State& s = detail::S();
    s.dx[g].store(std::clamp(dx, -1280.0f, 1280.0f));
    s.dy[g].store(std::clamp(dy, -720.0f, 720.0f));
    s.size[g].store(std::clamp(size, kSizeMin, kSizeMax));
    detail::Refresh();
    return true;
}

/** Sets a zone from a settings key like "hud_pos_tl" (false if it is not one). */
inline bool SetFromSetting(const char* setting, const char* value) {
    static constexpr char kPrefix[] = "hud_pos_";
    if (strncmp(setting, kPrefix, sizeof(kPrefix) - 1) != 0) return false;
    return Set(setting + sizeof(kPrefix) - 1, value);
}

}  // namespace dsr::hud

// ---------------------------------------------------------------------------------------------------------------------
// Second-screen HUD (dual-screen handhelds such as the AYN Thor). The zones above (life / stamina bars, equipped items,
// souls, boss bar) can be drawn on the second screen instead of the game's: their draws go into a "canvas" image
// (kCanvasW x kCanvasH, the size of the Thor's lower screen; any other screen shows it with bars) that the renderer
// presents on a surface of its own, and they are no longer drawn on the game's screen.
//
//   hud2        = 0 / 1               master switch (the second screen window itself is made by the Java side)
//   hud2_bg     = 000000 / stone / RRGGBB   the background: black (OLED, default), a dark stone texture, or a colour (hex)
//   hud2_zones  = tl,bl,br            which zones go to the second screen (tl tr bl br bc, or "none")
//   hud2_pos_tl = x,y,scale           where a zone's top left corner lands on the canvas (canvas pixels) and how many
//                                     canvas pixels one 1280x720 layout unit takes (1.8 by default); optional
//
// A zone shown on the canvas is the same part of the game's layout as the zone rectangle in hud::kZoneRects: its left /
// top edge is `x,y` on the canvas; what the game parks outside the layout's left / top edge is cut off.
//
// Written by the settings code (any thread), read by the renderer for every HUD draw: plain atomics, no locks.
// ---------------------------------------------------------------------------------------------------------------------
namespace dsr::hud2 {

constexpr int kCanvasW = 1240, kCanvasH = 1080;
constexpr float kScaleMin = 0.5f, kScaleMax = 4.0f;
constexpr float kMargin = 24.0f;         // canvas pixels between a default placement and the canvas edge
constexpr float kDefaultScale = 1.8f;

struct Place {
    float x, y, scale;
};

// The equipped-items cross (zone bl: up = spell, left / right = hand items, down = item), in 1280x720 layout units:
// the centre of its four slots and their half size. The cross is not at the zone's middle: the game keeps it near the
// zone's left side, so the default place of the zone centres the CROSS (kCrossCentreX), not the zone, on the canvas.
// Measured on a Thor at scale 1.8.
// Measured on a Thor (second-screen screenshot at scale 1.8, place 188,480).
constexpr float kCrossCentreX = 231.5f;   // the middle of the cross
constexpr float kCrossCentreY = 543.5f;   // the middle of the cross with the item name and count under it
constexpr float kSlotCx[4] = {231.5f, 231.5f, 138.0f, 326.0f};  // up, down, left, right
constexpr float kSlotCy[4] = {471.0f, 590.0f, 524.0f, 524.0f};
constexpr float kSlotHalfW = 46.0f;
constexpr float kSlotHalfH[4] = {56.0f, 60.0f, 55.0f, 55.0f};
// The life / stamina bars: the left edge and top of their ring in zone tl; the souls counter's right and bottom edge in
// zone br (layout units).
constexpr float kBarsLeftX = 80.0f, kBarsTopY = 58.0f;
constexpr float kSoulsRightX = 1182.0f, kSoulsBottomY = 670.0f;
// Default sizes: the items cross is shown larger than the rest (it is what the player touches).
constexpr float kCrossScale = 2.2f;

namespace detail {
constexpr float ZoneW(int g) { return hud::kZoneRects[g].x1 - hud::kZoneRects[g].x0; }
constexpr float ZoneH(int g) { return hud::kZoneRects[g].y1 - hud::kZoneRects[g].y0; }
// Each zone keeps the corner of the screen it has in the game: top zones at the top, bottom ones at the bottom.
constexpr Place DefaultPlace(int g) {
    const float w = ZoneW(g) * kDefaultScale, h = ZoneH(g) * kDefaultScale;
    switch (g) {
        case 0: return {30.0f - kBarsLeftX * kDefaultScale, 28.0f - kBarsTopY * kDefaultScale, kDefaultScale};  // tl: bars in the corner
        case 1: return {float(kCanvasW) - kMargin - w, kMargin, kDefaultScale};                        // tr
        case 2:  // bl: the cross (with its item name) in the middle of the screen
            return {float(kCanvasW) * 0.5f - kCrossCentreX * kCrossScale,
                    float(kCanvasH) * 0.5f + 10.0f - (kCrossCentreY - hud::kZoneRects[2].y0) * kCrossScale, kCrossScale};
        case 3:  // br: the souls counter in the bottom right corner
            return {float(kCanvasW) - kMargin - (kSoulsRightX - hud::kZoneRects[3].x0) * kDefaultScale,
                    float(kCanvasH) - kMargin - (kSoulsBottomY - hud::kZoneRects[3].y0) * kDefaultScale, kDefaultScale};
        default: return {(float(kCanvasW) - w) * 0.5f, float(kCanvasH) - kMargin - h, kDefaultScale};  // bc
    }
}
struct State {
    std::atomic<bool> on{true};  // the renderer also needs a second screen: without one nothing changes
    std::atomic<unsigned> mask{(1u << 0) | (1u << 2) | (1u << 3)};  // tl + bl + br (bars, items, souls)
    std::atomic<uint32_t> bg{0x000000u};                              // canvas background, 0xRRGGBB (OLED black)
    std::atomic<bool> stone{false};                                   // the stone texture instead of a plain colour
    std::atomic<float> x[hud::kGroups], y[hud::kGroups], scale[hud::kGroups];
    State() {
        for (int i = 0; i < hud::kGroups; i++) {
            const Place p = DefaultPlace(i);
            x[i].store(p.x);
            y[i].store(p.y);
            scale[i].store(p.scale);
        }
    }
};
inline State& S() {
    static State s;
    return s;
}
}  // namespace detail

/** Whether the second-screen HUD is switched on and has a zone to show (the renderer also needs the second screen). */
inline bool Routing() {
    detail::State& s = detail::S();
    return s.on.load(std::memory_order_relaxed) && s.mask.load(std::memory_order_relaxed) != 0;
}
/** The background colour as 0..1 floats. */
inline void Background(float rgb[3]) {
    const uint32_t c = detail::S().bg.load(std::memory_order_relaxed);
    rgb[0] = float((c >> 16) & 0xFF) / 255.0f;
    rgb[1] = float((c >> 8) & 0xFF) / 255.0f;
    rgb[2] = float(c & 0xFF) / 255.0f;
}
/** Whether the background is the stone texture (bg is then its average colour, for when nothing is drawn). */
inline bool Stone() { return detail::S().stone.load(std::memory_order_relaxed); }
/** Where the four item slots (up, down, left, right) are on the canvas: out[i] = {x0, y0, x1, y1}, canvas pixels. */
inline void ItemSlots(float out[4][4]);
/** Whether zone g is shown on the second screen. */
inline bool Has(int g) {
    return g >= 0 && g < hud::kGroups && (detail::S().mask.load(std::memory_order_relaxed) >> g & 1u) != 0;
}
inline Place Get(int g) {
    detail::State& s = detail::S();
    return {s.x[g].load(std::memory_order_relaxed), s.y[g].load(std::memory_order_relaxed),
            s.scale[g].load(std::memory_order_relaxed)};
}

inline void ItemSlots(float out[4][4]) {
    const Place pl = Get(2);  // zone bl
    const hud::Rect& zr = hud::kZoneRects[2];
    for (int i = 0; i < 4; i++) {
        out[i][0] = pl.x + (kSlotCx[i] - kSlotHalfW - zr.x0) * pl.scale;
        out[i][1] = pl.y + (kSlotCy[i] - kSlotHalfH[i] - zr.y0) * pl.scale;
        out[i][2] = pl.x + (kSlotCx[i] + kSlotHalfW - zr.x0) * pl.scale;
        out[i][3] = pl.y + (kSlotCy[i] + kSlotHalfH[i] - zr.y0) * pl.scale;
    }
}

/** "tl,bl" -> mask; "none" or empty -> 0. False if a name is not a zone (nothing changes then). */
inline bool ParseZones(const char* text, unsigned* mask) {
    unsigned m = 0;
    const char* p = text ? text : "";
    while (*p) {
        while (*p == ' ' || *p == ',') p++;
        const char* e = p;
        while (*e && *e != ',' && *e != ' ') e++;
        const size_t n = size_t(e - p);
        if (n == 0) break;
        if (n == 4 && !strncmp(p, "none", 4)) {
            // no zones
        } else {
            int g = -1;
            for (int i = 0; i < hud::kGroups; i++)
                if (strlen(hud::kDefs[i].key) == n && !strncmp(p, hud::kDefs[i].key, n)) g = i;
            if (g < 0) return false;
            m |= 1u << g;
        }
        p = e;
    }
    *mask = m;
    return true;
}

/** Applies a settings key (hud2, hud2_zones, hud2_pos_<zone>). False if the key or its text is not understood. */
inline bool SetFromSetting(const char* setting, const char* value) {
    detail::State& s = detail::S();
    if (!strcmp(setting, "hud2")) {
        s.on.store(value && atoi(value) != 0);
        return true;
    }
    if (!strcmp(setting, "hud2_bg")) {
        if (value && !strcmp(value, "stone")) {
            s.bg.store(0x1c1c1cu);
            s.stone.store(true);
            return true;
        }
        char* end = nullptr;
        const unsigned long v = value ? strtoul(value, &end, 16) : 0;
        if (!value || end == value || v > 0xFFFFFFul) return false;
        s.bg.store(uint32_t(v));
        s.stone.store(false);
        return true;
    }
    if (!strcmp(setting, "hud2_zones")) {
        unsigned m = 0;
        if (!ParseZones(value, &m)) return false;
        s.mask.store(m);
        return true;
    }
    static constexpr char kPrefix[] = "hud2_pos_";
    if (strncmp(setting, kPrefix, sizeof(kPrefix) - 1) != 0) return false;
    int g = -1;
    for (int i = 0; i < hud::kGroups; i++)
        if (!strcmp(setting + sizeof(kPrefix) - 1, hud::kDefs[i].key)) g = i;
    if (g < 0) return false;
    Place p = detail::DefaultPlace(g);
    if (value && *value) {
        float x = 0, y = 0, sc = p.scale;
        if (sscanf(value, "%f,%f,%f", &x, &y, &sc) < 2) return false;  // the scale may be left out
        if (!std::isfinite(x) || !std::isfinite(y) || !std::isfinite(sc)) return false;
        p = {std::clamp(x, -float(kCanvasW), 2.0f * kCanvasW), std::clamp(y, -float(kCanvasH), 2.0f * kCanvasH),
             std::clamp(sc, kScaleMin, kScaleMax)};
    }
    s.x[g].store(p.x);
    s.y[g].store(p.y);
    s.scale[g].store(p.scale);
    return true;
}

}  // namespace dsr::hud2
