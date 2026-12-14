#!/usr/bin/env python3
"""Play a GyroCam segment with its sensor log overlaid.

usage: python view_segment.py VIDEO.mp4 LOG.json     (pip install opencv-python numpy)
keys: space = pause, q/Esc = quit
"""
import json, sys
import cv2
import numpy as np

video, log_path = sys.argv[1:3]
log = json.load(open(log_path))
assert log.get("format") == "gyrocam-sensors" and log.get("version") == 1, "unsupported log"

samples, frames, gps = log["samples"], log["frames"], log.get("gps", [])
s_t = np.array([s["t"] for s in samples], float)
f_media = np.array([f["media_time"] for f in frames], float)
f_t = np.array([f["t"] for f in frames], float)
g_t = np.array([g["t"] for g in gps], float)

def nearest(times, t):
    return int(np.abs(times - t).argmin())

cap = cv2.VideoCapture(video)
delay = int(1000 / (cap.get(cv2.CAP_PROP_FPS) or 30))
paused = False
while True:
    if not paused:
        ok, img = cap.read()
        if not ok:
            break
        media = cap.get(cv2.CAP_PROP_POS_MSEC) / 1000
        # video time -> segment time (ms) via the per-frame table, then nearest sample/fix
        t = float(np.interp(media, f_media, f_t)) if len(f_t) else media * 1000
        lines = [f"t={t / 1000:.2f}s"]
        if len(s_t):
            s = samples[nearest(s_t, t)]
            lines += [f"acc {s['ax']:+6.2f} {s['ay']:+6.2f} {s['az']:+6.2f} m/s2",
                      f"gyro {s['ra']:+7.1f} {s['rb']:+7.1f} {s['rg']:+7.1f} deg/s"]
        if len(g_t):
            g = gps[nearest(g_t, t)]
            lines.append(f"gps {g['lat']:.6f} {g['lon']:.6f} {g.get('spd') or 0:.1f} m/s")
        else:
            lines.append("gps: no fix")
        for i, text in enumerate(lines):
            y = 28 + 28 * i
            cv2.putText(img, text, (12, y), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 0, 0), 4)
            cv2.putText(img, text, (12, y), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 1)
        cv2.imshow("GyroCam", img)
    k = cv2.waitKey(delay) & 0xFF
    if k in (ord("q"), 27):
        break
    if k == ord(" "):
        paused = not paused
cap.release()
cv2.destroyAllWindows()
