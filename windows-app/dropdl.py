"""DropDL — Lightweight Portrait-Only yt-dlp Downloader for Windows."""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import tkinter as tk
from dataclasses import dataclass, field, asdict
from datetime import datetime
from pathlib import Path
from tkinter import filedialog, messagebox
from typing import Dict, List, Optional

try:
    import yt_dlp
    YTDLP_AVAILABLE = True
except ImportError:
    yt_dlp = None
    YTDLP_AVAILABLE = False

# ---------------------------------------------------------------------------
# Theme
# ---------------------------------------------------------------------------
BG = "#0B0E14"
SURFACE = "#141923"
SURFACE_ALT = "#1C2230"
BORDER = "#262E3F"
ACCENT = "#7C5CFF"
ACCENT_HOVER = "#9278FF"
CYAN = "#22D3EE"
GREEN = "#10B981"
AMBER = "#F59E0B"
RED = "#EF4444"
TEXT = "#F3F5F8"
TEXT_SUB = "#8E99AD"
TEXT_MUTED = "#5C667A"

WIN_W = 420
WIN_H = 760
NAV_H = 66

FORMATS = [
    ("best", "Best Video"),
    ("1080p", "1080p MP4"),
    ("720p", "720p MP4"),
    ("mp3", "MP3 Audio"),
    ("m4a", "M4A Audio"),
]

FORMAT_LABELS = dict(FORMATS)

APP_DATA_DIR = Path(os.environ.get("APPDATA", Path.home())) / "DropDL"
HISTORY_FILE = APP_DATA_DIR / "history.json"
DEFAULT_DOWNLOAD_DIR = Path.home() / "Downloads" / "DropDL"

URL_RE = re.compile(r"https?://\S+", re.IGNORECASE)


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def format_bytes(num: Optional[float]) -> str:
    if not num or num <= 0:
        return "0 B"
    units = ["B", "KB", "MB", "GB", "TB"]
    size = float(num)
    for u in units:
        if size < 1024 or u == units[-1]:
            return f"{size:.1f} {u}" if u != "B" else f"{int(size)} B"
        size /= 1024
    return f"{size:.1f} TB"


def format_speed(bps: Optional[float]) -> str:
    if not bps or bps <= 0:
        return "--"
    return f"{format_bytes(bps)}/s"


def format_eta(seconds: Optional[float]) -> str:
    if seconds is None or seconds < 0:
        return "--:--"
    s = int(seconds)
    if s >= 3600:
        return f"{s // 3600}:{(s % 3600) // 60:02d}:{s % 60:02d}"
    return f"{s // 60:02d}:{s % 60:02d}"


def short_text(text: str, limit: int = 44) -> str:
    text = (text or "").strip()
    if len(text) <= limit:
        return text
    return text[: limit - 1] + "…"


def short_path(path_str: str, limit: int = 34) -> str:
    if len(path_str) <= limit:
        return path_str
    return "…" + path_str[-(limit - 1):]


def detect_ffmpeg() -> Optional[str]:
    return shutil.which("ffmpeg")


# ---------------------------------------------------------------------------
# Data Model
# ---------------------------------------------------------------------------
@dataclass
class DownloadItem:
    id: str
    url: str
    fmt: str = "best"
    output_dir: str = str(DEFAULT_DOWNLOAD_DIR)
    title: str = ""
    status: str = "Queued"  # Queued, Fetching, Downloading, Merging, Completed, Failed, Cancelled
    progress: float = 0.0   # 0..100
    speed: float = 0.0
    eta: Optional[float] = None
    downloaded_bytes: int = 0
    total_bytes: int = 0
    filepath: str = ""
    error: str = ""
    created_at: str = field(default_factory=lambda: datetime.now().strftime("%Y-%m-%d %H:%M"))

    @property
    def is_active(self) -> bool:
        return self.status in ("Queued", "Fetching", "Downloading", "Merging", "Cancelling")

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict) -> "DownloadItem":
        valid = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
        return cls(**valid)


class CancelledDownload(Exception):
    pass


# ---------------------------------------------------------------------------
# Custom Widgets
# ---------------------------------------------------------------------------
class FlatButton(tk.Label):
    def __init__(
        self,
        parent,
        text: str,
        command=None,
        bg: str = ACCENT,
        hover_bg: str = ACCENT_HOVER,
        fg: str = TEXT,
        font=("Segoe UI", 10, "bold"),
        padx: int = 12,
        pady: int = 7,
        **kwargs,
    ):
        super().__init__(
            parent,
            text=text,
            bg=bg,
            fg=fg,
            font=font,
            padx=padx,
            pady=pady,
            cursor="hand2",
            **kwargs,
        )
        self._bg = bg
        self._hover_bg = hover_bg
        self._command = command
        self._enabled = True

        self.bind("<Enter>", self._on_enter)
        self.bind("<Leave>", self._on_leave)
        self.bind("<Button-1>", self._on_click)

    def _on_enter(self, _e):
        if self._enabled:
            self.configure(bg=self._hover_bg)

    def _on_leave(self, _e):
        if self._enabled:
            self.configure(bg=self._bg)

    def _on_click(self, _e):
        if self._enabled and self._command:
            self._command()

    def set_colors(self, bg: str, hover_bg: Optional[str] = None, fg: Optional[str] = None):
        self._bg = bg
        self._hover_bg = hover_bg if hover_bg is not None else bg
        self.configure(bg=bg)
        if fg is not None:
            self.configure(fg=fg)


class ProgressBar(tk.Canvas):
    def __init__(self, parent, height: int = 8, bg: str = SURFACE, track: str = "#222A3A", fill: str = ACCENT):
        super().__init__(parent, height=height, bg=bg, highlightthickness=0, bd=0)
        self._track = track
        self._fill = fill
        self._value = 0.0
        self._height = height
        self.bind("<Configure>", lambda _e: self._draw())

    def set_progress(self, value: float, fill: Optional[str] = None):
        self._value = max(0.0, min(100.0, float(value)))
        if fill:
            self._fill = fill
        self._draw()

    def _draw(self):
        self.delete("all")
        w = max(self.winfo_width(), 20)
        h = self._height
        r = h // 2
        # Track
        self.create_rectangle(r, 0, w - r, h, fill=self._track, outline="")
        self.create_oval(0, 0, h, h, fill=self._track, outline="")
        self.create_oval(w - h, 0, w, h, fill=self._track, outline="")
        # Fill
        if self._value > 0:
            fw = max(h, int(w * (self._value / 100.0)))
            fw = min(w, fw)
            self.create_rectangle(r, 0, max(r, fw - r), h, fill=self._fill, outline="")
            self.create_oval(0, 0, h, h, fill=self._fill, outline="")
            self.create_oval(fw - h, 0, fw, h, fill=self._fill, outline="")


class ScrollFrame(tk.Frame):
    def __init__(self, parent, bg: str = BG):
        super().__init__(parent, bg=bg)
        self.canvas = tk.Canvas(self, bg=bg, highlightthickness=0, bd=0)
        self.scrollbar = tk.Scrollbar(self, orient="vertical", command=self.canvas.yview, width=8)
        self.inner = tk.Frame(self.canvas, bg=bg)

        self.inner.bind(
            "<Configure>",
            lambda _e: self.canvas.configure(scrollregion=self.canvas.bbox("all")),
        )
        self._win_id = self.canvas.create_window((0, 0), window=self.inner, anchor="nw")
        self.canvas.bind(
            "<Configure>",
            lambda e: self.canvas.itemconfigure(self._win_id, width=e.width),
        )
        self.canvas.configure(yscrollcommand=self.scrollbar.set)

        self.canvas.pack(side="left", fill="both", expand=True)
        self.scrollbar.pack(side="right", fill="y")

        self.canvas.bind("<Enter>", lambda _e: self.canvas.bind_all("<MouseWheel>", self._on_wheel))
        self.canvas.bind("<Leave>", lambda _e: self.canvas.unbind_all("<MouseWheel>"))

    def _on_wheel(self, event):
        self.canvas.yview_scroll(int(-1 * (event.delta / 120)), "units")


# ---------------------------------------------------------------------------
# Main Application
# ---------------------------------------------------------------------------
class DropDLApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("DropDL • yt-dlp")
        self.root.configure(bg=BG)
        self.root.resizable(False, False)  # Strict portrait-only lock

        # Center portrait window
        sx = self.root.winfo_screenwidth()
        sy = self.root.winfo_screenheight()
        x = max(0, (sx - WIN_W) // 2)
        y = max(0, (sy - WIN_H) // 2 - 20)
        self.root.geometry(f"{WIN_W}x{WIN_H}+{x}+{y}")

        self.ffmpeg_path = detect_ffmpeg()
        self.selected_format = "best"
        self.output_dir = str(DEFAULT_DOWNLOAD_DIR)
        self.active_tab = "drop"  # "drop", "downloading", "progress"

        self.items: List[DownloadItem] = []
        self.items_lock = threading.Lock()
        self.cancel_events: Dict[str, threading.Event] = {}
        self.last_clipboard = ""
        self._id_counter = int(time.time() * 1000)

        self._load_history()
        self._build_ui()
        self._switch_tab("drop")

        # Periodic UI refresh & clipboard monitor
        self.root.after(250, self._tick_ui)
        self.root.after(800, self._check_clipboard)
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    # ---- Persistence ----
    def _load_history(self):
        try:
            if HISTORY_FILE.exists():
                raw = json.loads(HISTORY_FILE.read_text(encoding="utf-8"))
                for d in raw:
                    item = DownloadItem.from_dict(d)
                    if item.is_active:
                        item.status = "Cancelled"
                        item.error = "App closed before completion"
                    self.items.append(item)
        except Exception:
            self.items = []

    def _save_history(self):
        try:
            APP_DATA_DIR.mkdir(parents=True, exist_ok=True)
            with self.items_lock:
                data = [it.to_dict() for it in self.items[:100]]
            HISTORY_FILE.write_text(json.dumps(data, indent=2), encoding="utf-8")
        except Exception:
            pass

    def _on_close(self):
        for ev in self.cancel_events.values():
            ev.set()
        self._save_history()
        self.root.destroy()

    # ---- UI Construction ----
    def _build_ui(self):
        # Top Header
        header = tk.Frame(self.root, bg=SURFACE, height=58)
        header.pack(fill="x", side="top")
        header.pack_propagate(False)

        left = tk.Frame(header, bg=SURFACE)
        left.pack(side="left", padx=16, pady=12)

        dot = tk.Canvas(left, width=12, height=12, bg=SURFACE, highlightthickness=0)
        dot.create_oval(1, 1, 11, 11, fill=ACCENT, outline="")
        dot.pack(side="left", padx=(0, 8))

        tk.Label(left, text="DropDL", bg=SURFACE, fg=TEXT, font=("Segoe UI", 14, "bold")).pack(side="left")
        tk.Label(left, text=" yt-dlp", bg=SURFACE, fg=CYAN, font=("Segoe UI", 10, "bold")).pack(side="left", pady=(3, 0))

        right = tk.Frame(header, bg=SURFACE)
        right.pack(side="right", padx=16)

        ff_color = GREEN if self.ffmpeg_path else AMBER
        ff_text = "FFmpeg ON" if self.ffmpeg_path else "No FFmpeg"
        tk.Label(
            right,
            text=ff_text,
            bg="#182623" if self.ffmpeg_path else "#2B2214",
            fg=ff_color,
            font=("Segoe UI", 8, "bold"),
            padx=8,
            pady=3,
        ).pack(side="right")

        tk.Frame(self.root, bg=BORDER, height=1).pack(fill="x")

        # Body container
        self.body = tk.Frame(self.root, bg=BG)
        self.body.pack(fill="both", expand=True)

        self.tab_frames: Dict[str, tk.Frame] = {
            "drop": tk.Frame(self.body, bg=BG),
            "downloading": tk.Frame(self.body, bg=BG),
            "progress": tk.Frame(self.body, bg=BG),
        }

        self._build_drop_tab(self.tab_frames["drop"])
        self._build_downloading_tab(self.tab_frames["downloading"])
        self._build_progress_tab(self.tab_frames["progress"])

        # Bottom Navigation Bar
        tk.Frame(self.root, bg=BORDER, height=1).pack(fill="x", side="bottom")
        nav = tk.Frame(self.root, bg=SURFACE, height=NAV_H)
        nav.pack(fill="x", side="bottom")
        nav.pack_propagate(False)

        self.nav_buttons: Dict[str, tuple[tk.Frame, tk.Label, tk.Label, tk.Frame]] = {}
        tabs = [
            ("drop", "⬇", "Drop Link"),
            ("downloading", "⟳", "Downloading"),
            ("progress", "✓", "Progress"),
        ]
        for key, icon, label in tabs:
            btn = tk.Frame(nav, bg=SURFACE, cursor="hand2")
            btn.pack(side="left", fill="both", expand=True)

            indicator = tk.Frame(btn, bg=SURFACE, height=3)
            indicator.pack(fill="x", side="top")

            ic_lbl = tk.Label(btn, text=icon, bg=SURFACE, fg=TEXT_MUTED, font=("Segoe UI Symbol", 14, "bold"))
            ic_lbl.pack(pady=(6, 0))

            tx_lbl = tk.Label(btn, text=label, bg=SURFACE, fg=TEXT_MUTED, font=("Segoe UI", 9, "bold"))
            tx_lbl.pack(pady=(0, 6))

            for widget in (btn, ic_lbl, tx_lbl):
                widget.bind("<Button-1>", lambda _e, k=key: self._switch_tab(k))

            self.nav_buttons[key] = (btn, ic_lbl, tx_lbl, indicator)

    # ---- Tab 1: Drop Link ----
    def _build_drop_tab(self, parent: tk.Frame):
        pad = tk.Frame(parent, bg=BG)
        pad.pack(fill="both", expand=True, padx=16, pady=14)

        # Clipboard banner (hidden by default)
        self.clip_banner = tk.Frame(pad, bg="#192133", highlightbackground=CYAN, highlightthickness=1)
        self.clip_label = tk.Label(
            self.clip_banner, text="", bg="#192133", fg=CYAN, font=("Segoe UI", 9), anchor="w"
        )
        self.clip_label.pack(side="left", padx=10, pady=7, fill="x", expand=True)
        FlatButton(
            self.clip_banner,
            text="Use",
            command=self._use_clipboard_url,
            bg=CYAN,
            hover_bg="#3CE0F8",
            fg="#071018",
            font=("Segoe UI", 8, "bold"),
            padx=10,
            pady=3,
        ).pack(side="right", padx=8, pady=5)

        # Drop zone card
        drop_card = tk.Canvas(pad, height=136, bg=SURFACE, highlightthickness=0, cursor="hand2")
        drop_card.pack(fill="x", pady=(6, 12))
        drop_card.bind("<Configure>", lambda e: self._draw_drop_zone(drop_card, e.width, 136))
        drop_card.bind("<Button-1>", lambda _e: self._paste_url())

        # URL input card
        tk.Label(pad, text="VIDEO OR AUDIO LINK", bg=BG, fg=TEXT_MUTED, font=("Segoe UI", 8, "bold")).pack(
            anchor="w", pady=(2, 5)
        )
        url_row = tk.Frame(pad, bg=SURFACE_ALT, highlightbackground=BORDER, highlightthickness=1)
        url_row.pack(fill="x")

        self.url_var = tk.StringVar()
        self.url_entry = tk.Entry(
            url_row,
            textvariable=self.url_var,
            bg=SURFACE_ALT,
            fg=TEXT,
            insertbackground=CYAN,
            relief="flat",
            font=("Segoe UI", 10),
        )
        self.url_entry.pack(side="left", fill="x", expand=True, padx=10, pady=10)
        self.url_entry.bind("<Return>", lambda _e: self._start_download_from_input())

        btn_row = tk.Frame(pad, bg=BG)
        btn_row.pack(fill="x", pady=(8, 12))
        FlatButton(
            btn_row,
            text="Paste Link",
            command=self._paste_url,
            bg=SURFACE_ALT,
            hover_bg="#262F42",
            fg=TEXT,
            font=("Segoe UI", 9, "bold"),
            padx=12,
            pady=6,
        ).pack(side="left", padx=(0, 8))
        FlatButton(
            btn_row,
            text="Clear",
            command=lambda: self.url_var.set(""),
            bg=SURFACE_ALT,
            hover_bg="#262F42",
            fg=TEXT_SUB,
            font=("Segoe UI", 9),
            padx=12,
            pady=6,
        ).pack(side="left")

        # Format selector
        tk.Label(pad, text="QUALITY & FORMAT", bg=BG, fg=TEXT_MUTED, font=("Segoe UI", 8, "bold")).pack(
            anchor="w", pady=(2, 6)
        )
        fmt_grid = tk.Frame(pad, bg=BG)
        fmt_grid.pack(fill="x", pady=(0, 12))

        self.fmt_buttons: Dict[str, FlatButton] = {}
        for idx, (key, label) in enumerate(FORMATS):
            r, c = divmod(idx, 3)
            b = FlatButton(
                fmt_grid,
                text=label,
                command=lambda k=key: self._select_format(k),
                bg=ACCENT if key == self.selected_format else SURFACE,
                hover_bg=ACCENT_HOVER if key == self.selected_format else SURFACE_ALT,
                fg=TEXT if key == self.selected_format else TEXT_SUB,
                font=("Segoe UI", 9, "bold"),
                padx=8,
                pady=7,
            )
            b.grid(row=r, column=c, sticky="ew", padx=(0 if c == 0 else 6, 0), pady=(0, 6))
            fmt_grid.columnconfigure(c, weight=1)
            self.fmt_buttons[key] = b

        # Save location
        tk.Label(pad, text="SAVE FOLDER", bg=BG, fg=TEXT_MUTED, font=("Segoe UI", 8, "bold")).pack(
            anchor="w", pady=(2, 5)
        )
        dir_card = tk.Frame(pad, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1)
        dir_card.pack(fill="x", pady=(0, 14))

        self.dir_label = tk.Label(
            dir_card,
            text=short_path(self.output_dir),
            bg=SURFACE,
            fg=TEXT_SUB,
            font=("Segoe UI", 9),
            anchor="w",
        )
        self.dir_label.pack(side="left", padx=10, pady=9, fill="x", expand=True)

        FlatButton(
            dir_card,
            text="Browse",
            command=self._choose_folder,
            bg=SURFACE_ALT,
            hover_bg="#262F42",
            fg=TEXT,
            font=("Segoe UI", 8, "bold"),
            padx=10,
            pady=5,
        ).pack(side="right", padx=6, pady=5)

        # Download CTA
        self.download_btn = FlatButton(
            pad,
            text="⬇   Download Now",
            command=self._start_download_from_input,
            bg=ACCENT,
            hover_bg=ACCENT_HOVER,
            fg=TEXT,
            font=("Segoe UI", 12, "bold"),
            padx=14,
            pady=12,
        )
        self.download_btn.pack(fill="x", pady=(4, 12))

        # Status strip
        stats = tk.Frame(pad, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1)
        stats.pack(fill="x", side="bottom")
        self.drop_status_lbl = tk.Label(
            stats,
            text="Ready • Drop or paste any yt-dlp supported URL",
            bg=SURFACE,
            fg=TEXT_SUB,
            font=("Segoe UI", 9),
            pady=9,
        )
        self.drop_status_lbl.pack()

    def _draw_drop_zone(self, canvas: tk.Canvas, w: int, h: int):
        canvas.delete("all")
        canvas.create_rectangle(
            4, 4, w - 4, h - 4, outline=ACCENT, width=2, dash=(6, 4), fill="#121622"
        )
        cx, cy = w // 2, h // 2
        # Circle badge
        canvas.create_oval(cx - 22, cy - 42, cx + 22, cy + 2, fill="#1E1B3A", outline=ACCENT, width=1)
        canvas.create_text(cx, cy - 20, text="⬇", fill=CYAN, font=("Segoe UI Symbol", 16, "bold"))
        canvas.create_text(cx, cy + 18, text="Tap to Paste Link", fill=TEXT, font=("Segoe UI", 11, "bold"))
        canvas.create_text(
            cx, cy + 38, text="YouTube, TikTok, X, Instagram & 1000+ sites", fill=TEXT_SUB, font=("Segoe UI", 8)
        )

    # ---- Tab 2: Downloading ----
    def _build_downloading_tab(self, parent: tk.Frame):
        top = tk.Frame(parent, bg=BG)
        top.pack(fill="x", padx=16, pady=(14, 8))
        tk.Label(top, text="Active Downloads", bg=BG, fg=TEXT, font=("Segoe UI", 13, "bold")).pack(side="left")
        self.dl_count_lbl = tk.Label(top, text="0 active", bg=BG, fg=CYAN, font=("Segoe UI", 9, "bold"))
        self.dl_count_lbl.pack(side="right")

        self.dl_scroll = ScrollFrame(parent, bg=BG)
        self.dl_scroll.pack(fill="both", expand=True, padx=12, pady=(0, 8))
        self.dl_cards: Dict[str, dict] = {}
        self.dl_empty = tk.Label(
            self.dl_scroll.inner,
            text="\n\nNo active downloads\n\nGo to Drop Link to paste a URL\nand start downloading.",
            bg=BG,
            fg=TEXT_MUTED,
            font=("Segoe UI", 10),
            justify="center",
        )

    # ---- Tab 3: Progress ----
    def _build_progress_tab(self, parent: tk.Frame):
        pad = tk.Frame(parent, bg=BG)
        pad.pack(fill="x", padx=16, pady=(14, 8))

        hdr = tk.Frame(pad, bg=BG)
        hdr.pack(fill="x", pady=(0, 10))
        tk.Label(hdr, text="Overall Progress", bg=BG, fg=TEXT, font=("Segoe UI", 13, "bold")).pack(side="left")
        FlatButton(
            hdr,
            text="Clear Done",
            command=self._clear_completed,
            bg=SURFACE_ALT,
            hover_bg="#262F42",
            fg=TEXT_SUB,
            font=("Segoe UI", 8, "bold"),
            padx=10,
            pady=4,
        ).pack(side="right")

        # Summary card
        summary = tk.Frame(pad, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1)
        summary.pack(fill="x", pady=(0, 6))

        kpi_row = tk.Frame(summary, bg=SURFACE)
        kpi_row.pack(fill="x", padx=10, pady=(10, 8))

        self.kpi_done = self._make_kpi(kpi_row, "COMPLETED", "0", GREEN)
        self.kpi_active = self._make_kpi(kpi_row, "ACTIVE", "0", CYAN)
        self.kpi_failed = self._make_kpi(kpi_row, "FAILED", "0", RED)

        ov_row = tk.Frame(summary, bg=SURFACE)
        ov_row.pack(fill="x", padx=12, pady=(0, 10))
        self.overall_pct_lbl = tk.Label(ov_row, text="0%", bg=SURFACE, fg=TEXT, font=("Segoe UI", 9, "bold"))
        self.overall_pct_lbl.pack(side="right")
        tk.Label(ov_row, text="Total Completion", bg=SURFACE, fg=TEXT_SUB, font=("Segoe UI", 9)).pack(side="left")

        self.overall_bar = ProgressBar(summary, height=9, bg=SURFACE, track="#222A3A", fill=GREEN)
        self.overall_bar.pack(fill="x", padx=12, pady=(0, 12))

        tk.Label(pad, text="HISTORY", bg=BG, fg=TEXT_MUTED, font=("Segoe UI", 8, "bold")).pack(
            anchor="w", pady=(6, 2)
        )

        self.prog_scroll = ScrollFrame(parent, bg=BG)
        self.prog_scroll.pack(fill="both", expand=True, padx=12, pady=(0, 8))
        self.prog_sig = None

    def _make_kpi(self, parent: tk.Frame, label: str, value: str, color: str) -> tk.Label:
        box = tk.Frame(parent, bg=SURFACE_ALT)
        box.pack(side="left", fill="x", expand=True, padx=4)
        val_lbl = tk.Label(box, text=value, bg=SURFACE_ALT, fg=color, font=("Segoe UI", 16, "bold"))
        val_lbl.pack(pady=(6, 0))
        tk.Label(box, text=label, bg=SURFACE_ALT, fg=TEXT_MUTED, font=("Segoe UI", 7, "bold")).pack(pady=(0, 6))
        return val_lbl

    # ---- Navigation ----
    def _switch_tab(self, key: str):
        self.active_tab = key
        for k, frame in self.tab_frames.items():
            if k == key:
                frame.pack(fill="both", expand=True)
            else:
                frame.pack_forget()

        for k, (btn, ic, tx, ind) in self.nav_buttons.items():
            active = k == key
            ind.configure(bg=ACCENT if active else SURFACE)
            ic.configure(fg=ACCENT if active else TEXT_MUTED)
            tx.configure(fg=TEXT if active else TEXT_MUTED)

        self._refresh_downloading_tab(force=True)
        self._refresh_progress_tab(force=True)

    # ---- Actions ----
    def _select_format(self, key: str):
        self.selected_format = key
        for k, btn in self.fmt_buttons.items():
            if k == key:
                btn.set_colors(ACCENT, ACCENT_HOVER, TEXT)
            else:
                btn.set_colors(SURFACE, SURFACE_ALT, TEXT_SUB)

    def _choose_folder(self):
        chosen = filedialog.askdirectory(initialdir=self.output_dir, title="Select Download Folder")
        if chosen:
            self.output_dir = chosen
            self.dir_label.configure(text=short_path(chosen))

    def _paste_url(self):
        try:
            clip = self.root.clipboard_get().strip()
        except Exception:
            return
        m = URL_RE.search(clip)
        if m:
            self.url_var.set(m.group(0))
            self.drop_status_lbl.configure(text="Link pasted from clipboard", fg=CYAN)
        elif clip:
            self.url_var.set(clip)

    def _use_clipboard_url(self):
        if self.last_clipboard:
            self.url_var.set(self.last_clipboard)
            self.clip_banner.pack_forget()

    def _check_clipboard(self):
        try:
            clip = self.root.clipboard_get().strip()
            m = URL_RE.search(clip)
            if m:
                url = m.group(0)
                if url != self.last_clipboard and url != self.url_var.get().strip():
                    self.last_clipboard = url
                    self.clip_label.configure(text=f"Detected: {short_text(url, 32)}")
                    self.clip_banner.pack(fill="x", pady=(0, 6), before=self.clip_banner.master.winfo_children()[1])
        except Exception:
            pass
        self.root.after(1500, self._check_clipboard)

    def _start_download_from_input(self):
        if not YTDLP_AVAILABLE:
            messagebox.showerror("Missing yt-dlp", "yt-dlp is not bundled or installed.")
            return
        url = self.url_var.get().strip()
        if not url or not url.startswith(("http://", "https://")):
            self.drop_status_lbl.configure(text="Please paste a valid http/https URL", fg=AMBER)
            return

        self._id_counter += 1
        item = DownloadItem(
            id=str(self._id_counter),
            url=url,
            fmt=self.selected_format,
            output_dir=self.output_dir,
            title=url,
            status="Queued",
        )
        with self.items_lock:
            self.items.insert(0, item)

        self.url_var.set("")
        self.clip_banner.pack_forget()
        self.drop_status_lbl.configure(text="Added to queue! Switching to Downloading…", fg=GREEN)
        self._launch_worker(item)
        self._switch_tab("downloading")

    def _retry_item(self, item_id: str):
        with self.items_lock:
            target = next((it for it in self.items if it.id == item_id), None)
            if not target or target.is_active:
                return
            target.status = "Queued"
            target.progress = 0.0
            target.speed = 0.0
            target.eta = None
            target.downloaded_bytes = 0
            target.total_bytes = 0
            target.error = ""
        self._launch_worker(target)
        self._switch_tab("downloading")

    def _cancel_item(self, item_id: str):
        ev = self.cancel_events.get(item_id)
        if ev:
            ev.set()
        with self.items_lock:
            target = next((it for it in self.items if it.id == item_id), None)
            if target and target.is_active:
                target.status = "Cancelling"

    def _remove_item(self, item_id: str):
        with self.items_lock:
            self.items = [it for it in self.items if it.id != item_id]
        self._save_history()
        self._refresh_progress_tab(force=True)

    def _clear_completed(self):
        with self.items_lock:
            self.items = [it for it in self.items if it.is_active]
        self._save_history()
        self._refresh_progress_tab(force=True)

    def _open_file(self, path_str: str):
        if path_str and os.path.exists(path_str):
            os.startfile(path_str)
        else:
            messagebox.showinfo("File not found", "The downloaded file may have been moved or deleted.")

    def _open_folder(self, path_str: str, fallback_dir: str):
        if path_str and os.path.exists(path_str):
            subprocess.Popen(["explorer", "/select,", os.path.normpath(path_str)])
        elif fallback_dir and os.path.isdir(fallback_dir):
            os.startfile(fallback_dir)

    # ---- Worker Thread ----
    def _launch_worker(self, item: DownloadItem):
        ev = threading.Event()
        self.cancel_events[item.id] = ev
        t = threading.Thread(target=self._run_download, args=(item, ev), daemon=True)
        t.start()

    def _build_ydl_opts(self, item: DownloadItem, cancel_event: threading.Event) -> dict:
        Path(item.output_dir).mkdir(parents=True, exist_ok=True)
        outtmpl = os.path.join(item.output_dir, "%(title).120s.%(ext)s")

        def hook(d: dict):
            if cancel_event.is_set():
                raise CancelledDownload("Cancelled by user")
            status = d.get("status")
            info = d.get("info_dict") or {}
            title = info.get("title")
            with self.items_lock:
                if title:
                    item.title = title
                if status == "downloading":
                    item.status = "Downloading"
                    total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
                    downloaded = d.get("downloaded_bytes") or 0
                    item.total_bytes = int(total)
                    item.downloaded_bytes = int(downloaded)
                    if total > 0:
                        item.progress = min(99.9, (downloaded / total) * 100.0)
                    item.speed = float(d.get("speed") or 0.0)
                    item.eta = d.get("eta")
                elif status == "finished":
                    item.status = "Merging"
                    item.progress = 99.5
                    item.speed = 0.0
                    item.eta = 0
                    if d.get("filename"):
                        item.filepath = d["filename"]

        opts = {
            "outtmpl": outtmpl,
            "progress_hooks": [hook],
            "noplaylist": True,
            "quiet": True,
            "no_warnings": True,
            "retries": 5,
            "fragment_retries": 5,
            "concurrent_fragment_downloads": 4,
        }

        if self.ffmpeg_path:
            opts["ffmpeg_location"] = os.path.dirname(self.ffmpeg_path)

        fmt = item.fmt
        if fmt == "mp3":
            if self.ffmpeg_path:
                opts["format"] = "bestaudio/best"
                opts["postprocessors"] = [
                    {
                        "key": "FFmpegExtractAudio",
                        "preferredcodec": "mp3",
                        "preferredquality": "192",
                    }
                ]
            else:
                opts["format"] = "bestaudio[ext=m4a]/bestaudio/best"
        elif fmt == "m4a":
            opts["format"] = "bestaudio[ext=m4a]/bestaudio/best"
        elif fmt == "1080p":
            opts["format"] = (
                "bv*[height<=1080]+ba/b[height<=1080]/best"
                if self.ffmpeg_path
                else "best[height<=1080]/best"
            )
            if self.ffmpeg_path:
                opts["merge_output_format"] = "mp4"
        elif fmt == "720p":
            opts["format"] = (
                "bv*[height<=720]+ba/b[height<=720]/best"
                if self.ffmpeg_path
                else "best[height<=720]/best"
            )
            if self.ffmpeg_path:
                opts["merge_output_format"] = "mp4"
        else:
            opts["format"] = "bv*+ba/b" if self.ffmpeg_path else "best"
            if self.ffmpeg_path:
                opts["merge_output_format"] = "mp4"

        return opts

    def _run_download(self, item: DownloadItem, cancel_event: threading.Event):
        with self.items_lock:
            item.status = "Fetching"
        try:
            opts = self._build_ydl_opts(item, cancel_event)
            with yt_dlp.YoutubeDL(opts) as ydl:
                info = ydl.extract_info(item.url, download=True)
                if info:
                    with self.items_lock:
                        item.title = info.get("title") or item.title
                        # Resolve final merged/converted filename
                        final_path = ""
                        req_dl = info.get("requested_downloads") or []
                        if req_dl and req_dl[0].get("filepath"):
                            final_path = req_dl[0]["filepath"]
                        else:
                            final_path = ydl.prepare_filename(info)
                            if item.fmt == "mp3" and self.ffmpeg_path:
                                final_path = os.path.splitext(final_path)[0] + ".mp3"
                            elif item.fmt in ("best", "1080p", "720p") and self.ffmpeg_path:
                                mp4_path = os.path.splitext(final_path)[0] + ".mp4"
                                if os.path.exists(mp4_path):
                                    final_path = mp4_path
                        item.filepath = final_path
                        if os.path.exists(final_path):
                            item.total_bytes = os.path.getsize(final_path)
                            item.downloaded_bytes = item.total_bytes
            with self.items_lock:
                item.status = "Completed"
                item.progress = 100.0
                item.speed = 0.0
                item.eta = 0
        except CancelledDownload:
            with self.items_lock:
                item.status = "Cancelled"
                item.speed = 0.0
                item.eta = None
                item.error = "Cancelled by user"
        except Exception as exc:
            msg = str(exc)
            if "Cancelled by user" in msg or cancel_event.is_set():
                with self.items_lock:
                    item.status = "Cancelled"
                    item.error = "Cancelled by user"
            else:
                with self.items_lock:
                    item.status = "Failed"
                    item.error = short_text(msg.replace("ERROR: ", ""), 90)
            with self.items_lock:
                item.speed = 0.0
                item.eta = None
        finally:
            self.cancel_events.pop(item.id, None)
            self._save_history()

    # ---- Periodic UI Refresh ----
    def _tick_ui(self):
        with self.items_lock:
            active_count = sum(1 for it in self.items if it.is_active)

        # Update nav badge text
        _, _, tx, _ = self.nav_buttons["downloading"]
        tx.configure(text=f"Downloading ({active_count})" if active_count else "Downloading")

        if self.active_tab == "downloading":
            self._refresh_downloading_tab(force=False)
        elif self.active_tab == "progress":
            self._refresh_progress_tab(force=False)

        self.root.after(250, self._tick_ui)

    def _refresh_downloading_tab(self, force: bool = False):
        with self.items_lock:
            active_items = [it for it in self.items if it.is_active]

        self.dl_count_lbl.configure(text=f"{len(active_items)} active")
        active_ids = {it.id for it in active_items}

        # Remove cards no longer active
        for cid in list(self.dl_cards.keys()):
            if cid not in active_ids:
                self.dl_cards[cid]["frame"].destroy()
                del self.dl_cards[cid]

        if not active_items:
            self.dl_empty.pack(pady=80, fill="x")
            return
        self.dl_empty.pack_forget()

        for it in active_items:
            if it.id not in self.dl_cards:
                card = tk.Frame(
                    self.dl_scroll.inner, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1
                )
                card.pack(fill="x", padx=4, pady=5)

                top = tk.Frame(card, bg=SURFACE)
                top.pack(fill="x", padx=10, pady=(9, 2))
                title_lbl = tk.Label(
                    top, text="", bg=SURFACE, fg=TEXT, font=("Segoe UI", 9, "bold"), anchor="w"
                )
                title_lbl.pack(side="left", fill="x", expand=True)
                status_lbl = tk.Label(
                    top, text="", bg=SURFACE_ALT, fg=CYAN, font=("Segoe UI", 7, "bold"), padx=6, pady=2
                )
                status_lbl.pack(side="right", padx=(6, 0))

                sub = tk.Frame(card, bg=SURFACE)
                sub.pack(fill="x", padx=10, pady=(0, 6))
                fmt_lbl = tk.Label(
                    sub,
                    text=FORMAT_LABELS.get(it.fmt, it.fmt),
                    bg=SURFACE,
                    fg=TEXT_MUTED,
                    font=("Segoe UI", 8),
                )
                fmt_lbl.pack(side="left")

                pbar = ProgressBar(card, height=8, bg=SURFACE, track="#222A3A", fill=ACCENT)
                pbar.pack(fill="x", padx=10, pady=(0, 6))

                bot = tk.Frame(card, bg=SURFACE)
                bot.pack(fill="x", padx=10, pady=(0, 9))
                meta_lbl = tk.Label(bot, text="", bg=SURFACE, fg=TEXT_SUB, font=("Segoe UI", 8))
                meta_lbl.pack(side="left")

                FlatButton(
                    bot,
                    text="Cancel",
                    command=lambda iid=it.id: self._cancel_item(iid),
                    bg="#2B181B",
                    hover_bg="#3D2025",
                    fg=RED,
                    font=("Segoe UI", 8, "bold"),
                    padx=8,
                    pady=3,
                ).pack(side="right")

                self.dl_cards[it.id] = {
                    "frame": card,
                    "title": title_lbl,
                    "status": status_lbl,
                    "pbar": pbar,
                    "meta": meta_lbl,
                }

            w = self.dl_cards[it.id]
            w["title"].configure(text=short_text(it.title or it.url, 38))
            st_color = CYAN if it.status == "Downloading" else (AMBER if it.status in ("Fetching", "Merging") else TEXT_SUB)
            w["status"].configure(text=it.status, fg=st_color)
            bar_color = CYAN if it.status == "Merging" else ACCENT
            w["pbar"].set_progress(it.progress, fill=bar_color)

            size_txt = (
                f"{format_bytes(it.downloaded_bytes)} / {format_bytes(it.total_bytes)}"
                if it.total_bytes > 0
                else format_bytes(it.downloaded_bytes)
            )
            w["meta"].configure(
                text=f"{it.progress:.1f}%  •  {format_speed(it.speed)}  •  ETA {format_eta(it.eta)}  •  {size_txt}"
            )

    def _refresh_progress_tab(self, force: bool = False):
        with self.items_lock:
            snapshot = list(self.items)

        done = sum(1 for it in snapshot if it.status == "Completed")
        active = sum(1 for it in snapshot if it.is_active)
        failed = sum(1 for it in snapshot if it.status in ("Failed", "Cancelled"))

        self.kpi_done.configure(text=str(done))
        self.kpi_active.configure(text=str(active))
        self.kpi_failed.configure(text=str(failed))

        if snapshot:
            avg_pct = sum(
                100.0 if it.status == "Completed" else it.progress for it in snapshot
            ) / len(snapshot)
        else:
            avg_pct = 0.0
        self.overall_pct_lbl.configure(text=f"{avg_pct:.0f}%")
        self.overall_bar.set_progress(avg_pct, fill=GREEN if failed == 0 else ACCENT)

        history_items = [it for it in snapshot if not it.is_active]
        sig = tuple((it.id, it.status, it.progress, it.total_bytes, it.error) for it in history_items)
        if not force and sig == self.prog_sig:
            return
        self.prog_sig = sig

        for child in self.prog_scroll.inner.winfo_children():
            child.destroy()

        if not history_items:
            tk.Label(
                self.prog_scroll.inner,
                text="\n\nNo completed downloads yet.\n\nFinished, failed, and cancelled\nitems will appear here.",
                bg=BG,
                fg=TEXT_MUTED,
                font=("Segoe UI", 10),
                justify="center",
            ).pack(pady=60, fill="x")
            return

        for it in history_items:
            card = tk.Frame(
                self.prog_scroll.inner, bg=SURFACE, highlightbackground=BORDER, highlightthickness=1
            )
            card.pack(fill="x", padx=4, pady=4)

            top = tk.Frame(card, bg=SURFACE)
            top.pack(fill="x", padx=10, pady=(8, 2))
            tk.Label(
                top,
                text=short_text(it.title or it.url, 36),
                bg=SURFACE,
                fg=TEXT,
                font=("Segoe UI", 9, "bold"),
                anchor="w",
            ).pack(side="left", fill="x", expand=True)

            st_fg = GREEN if it.status == "Completed" else (RED if it.status == "Failed" else AMBER)
            tk.Label(
                top, text=it.status, bg=SURFACE_ALT, fg=st_fg, font=("Segoe UI", 7, "bold"), padx=6, pady=2
            ).pack(side="right", padx=(6, 0))

            meta_txt = f"{FORMAT_LABELS.get(it.fmt, it.fmt)}  •  {format_bytes(it.total_bytes)}  •  {it.created_at}"
            tk.Label(card, text=meta_txt, bg=SURFACE, fg=TEXT_MUTED, font=("Segoe UI", 8), anchor="w").pack(
                fill="x", padx=10
            )

            if it.error:
                tk.Label(
                    card, text=it.error, bg=SURFACE, fg=RED, font=("Segoe UI", 8), anchor="w", wraplength=350, justify="left"
                ).pack(fill="x", padx=10, pady=(2, 0))

            btns = tk.Frame(card, bg=SURFACE)
            btns.pack(fill="x", padx=10, pady=(6, 8))
            if it.status == "Completed":
                FlatButton(
                    btns,
                    text="Open File",
                    command=lambda p=it.filepath: self._open_file(p),
                    bg="#162923",
                    hover_bg="#1F3A31",
                    fg=GREEN,
                    font=("Segoe UI", 8, "bold"),
                    padx=9,
                    pady=3,
                ).pack(side="left", padx=(0, 6))
                FlatButton(
                    btns,
                    text="Folder",
                    command=lambda p=it.filepath, d=it.output_dir: self._open_folder(p, d),
                    bg=SURFACE_ALT,
                    hover_bg="#262F42",
                    fg=TEXT_SUB,
                    font=("Segoe UI", 8, "bold"),
                    padx=9,
                    pady=3,
                ).pack(side="left")
            else:
                FlatButton(
                    btns,
                    text="Retry",
                    command=lambda iid=it.id: self._retry_item(iid),
                    bg="#1F1A38",
                    hover_bg="#2C2452",
                    fg=ACCENT_HOVER,
                    font=("Segoe UI", 8, "bold"),
                    padx=9,
                    pady=3,
                ).pack(side="left", padx=(0, 6))

            FlatButton(
                btns,
                text="Remove",
                command=lambda iid=it.id: self._remove_item(iid),
                bg=SURFACE_ALT,
                hover_bg="#262F42",
                fg=TEXT_MUTED,
                font=("Segoe UI", 8),
                padx=8,
                pady=3,
            ).pack(side="right")


def main():
    root = tk.Tk()
    DropDLApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
