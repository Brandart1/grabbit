## New in this release
- Sections are cut without re-encoding: "Cutting…" now takes seconds instead of minutes, and the picture keeps its original quality and codec.
- "Max" sections of 4K videos (up to 2160p, VP9) download in parallel like the others instead of slowly.
- WebM and fallback downloads are cut the same fast way.
- The exact start is stored in the MP4 itself (an edit list). A few players that ignore it may show up to a couple of seconds before the chosen start.
