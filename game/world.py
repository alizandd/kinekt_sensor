"""Game state without any GUI, so it can be unit-tested."""
from __future__ import annotations

import math
import random
from dataclasses import dataclass, field

WIDTH, HEIGHT = 800, 520
CAT_RADIUS = 20
STAR_RADIUS = 18
HUD_TOP = 60  # keep stars below the title bar


@dataclass
class World:
    width: int = WIDTH
    height: int = HEIGHT
    x: float = WIDTH / 2
    y: float = HEIGHT / 2
    score: int = 0
    star: tuple = (150.0, 150.0)
    rng: random.Random = field(default_factory=random.Random)
    moving: bool = False

    def step(self, vx: float, vy: float, dt: float) -> bool:
        """Move Milo by velocity (px/s) for dt seconds. Returns True if a star was collected."""
        dt = max(0.0, min(dt, 0.1))   # avoid teleport after a window freeze
        nx = min(max(self.x + vx * dt, CAT_RADIUS), self.width - CAT_RADIUS)
        ny = min(max(self.y + vy * dt, HUD_TOP), self.height - CAT_RADIUS)
        self.moving = (nx, ny) != (self.x, self.y)
        self.x, self.y = nx, ny
        if math.hypot(self.x - self.star[0], self.y - self.star[1]) < CAT_RADIUS + STAR_RADIUS - 6:
            self.score += 1
            self.new_star()
            return True
        return False

    def new_star(self):
        for _ in range(200):
            sx = self.rng.uniform(40, self.width - 40)
            sy = self.rng.uniform(HUD_TOP + 20, self.height - 40)
            if math.hypot(sx - self.x, sy - self.y) > 140:
                self.star = (sx, sy)
                return
        self.star = (self.width - self.x, self.height - self.y)
