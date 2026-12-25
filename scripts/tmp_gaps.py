import re, pathlib
p = pathlib.Path("scripts/check_app_switching.py"); s = p.read_text()
i = s.index("    try:\n        check.step(\"music A starts\"")
j = s.index("    except (OSError, RuntimeError) as error:", i)
s = s[:i] + '''    try:
        check.step("music B starts", music(music_b), "B", "B")
        check.step("music B pauses", lambda: session["music"].flush(), "B", "silence")
        check.step("video V starts", video(video_v), "V", "V", within=6)
        session["video"].locked = True
        check.step("video V plays", lambda: None, "V", "V", within=1, hold=240)
        marks = check.steps[-1][1:3]
''' + s[j:]
s = s.replace("    sys.exit(1 if check.report() else 0)", '''    failed = check.report()
    data = b"".join(c for at, c in tv.chunks if marks[0] <= at <= marks[1])
    x = np.frombuffer(data[:len(data) // 4 * 4], "<i2")[::2] != 0
    edges = np.flatnonzero(np.diff(np.concatenate([[0], (~x).astype(int), [0]])))
    zeros = [(a / tv.rate, (b - a) / tv.rate) for a, b in zip(edges[::2], edges[1::2]) if b - a > tv.rate * 0.02]
    ats = [at for at, c in tv.chunks if marks[0] <= at <= marks[1]]
    late = sorted((b - a for a, b in zip(ats, ats[1:]) if b - a > 0.15), reverse=True)
    print("ZEROS", len(zeros), [(round(a, 1), round(b, 3)) for a, b in zeros][:20])
    print("LATE", len(late), [round(v, 2) for v in late[:10]], "recorded", round(len(x) / tv.rate, 1), "s of", round(marks[1] - marks[0], 1))
    sys.exit(0)''')
p.write_text(s)
