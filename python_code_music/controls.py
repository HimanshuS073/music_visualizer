# SPDX-FileCopyrightText: 2026 Himanshu_Sharma (HimanshuS073)
# SPDX-License-Identifier: GPL-3.0-or-later

"""Playback controls and status."""

from .playback import send_command


def pause_song(player):
    send_command(player, "set_property", "pause", True)
    return "Paused."


def resume_song(player):
    send_command(player, "set_property", "pause", False)
    return "Playing."


def play_pause(player):
    send_command(player, "cycle", "pause")
    if send_command(player, "get_property", "pause"):
        return "Paused."
    return "Playing."


def forward_song(player, seconds=10):
    send_command(player, "seek", abs(seconds), "relative+exact")
    return f"Forward {abs(seconds)} seconds."


def backward_song(player, seconds=10):
    send_command(player, "seek", -abs(seconds), "relative+exact")
    return f"Backward {abs(seconds)} seconds."


def get_status(player):
    process = player["player"]
    exit_code = process.poll() if process is not None else None
    running = process is not None and exit_code is None
    status = {
        "running": running,
        "ended": process is not None and exit_code == 0 and not player["cancelled"].is_set(),
        "failed": exit_code not in (None, 0) and not player["cancelled"].is_set(),
        "ready": False,
        "song": player["song"],
        "error": player["error"],
        "paused": None,
        "position": None,
        "duration": None,
    }
    if running:
        try:
            status["paused"] = send_command(player, "get_property", "pause")
            status["position"] = send_command(player, "get_property", "time-pos")
            status["duration"] = send_command(player, "get_property", "duration")
            status["ready"] = status["position"] is not None
        except OSError:
            pass
    return status
