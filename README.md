# CORE / BREAK

Minimalist physics-based circular brick breaker recreated with HTML5 Canvas 2D and procedural Web Audio API.

**Play online:** https://qydxyx.github.io/core-break/

## Features

- **Stage 12 Classic**: Exact symmetric **3,379** micro-brick grid with coral-to-cream radial shading, thin circular ring, narrow bottom bottleneck gate (`| |`), and inner horizontal blocker bar.
- **Anti-Tunneling Physics**: Dynamic sub-stepping keeps fast balls from clipping through narrow gate posts, walls, or bricks.
- **O(1) Grid & Offscreen Rendering**: `Uint8Array` spatial lookup + offscreen canvas brick caching keeps up to 320 balls running smoothly at 60 FPS.
- **Power-Ups**: `x3` (triples active balls, prioritizing balls already inside the core), `W` (`WIDE` paddle for 5s), `S` (`SLOW` motion for 6s).
- **4 Selectable Stages**: Stage 01 (Wide Gate), Stage 04 (Twin Bar), Stage 08 (Funnel), and Stage 12 (3,379 Classic — default).
- **Procedural Web Audio**: Rate-limited pentatonic chimes, core breach chord, and SFX toggle.

## Controls

- **Mouse / Touch**: Move or drag horizontally to control the paddle
- **Keyboard**: `←` / `→` or `A` / `D` to move · `Space` launch/pause · `R` restart · `M` mute
