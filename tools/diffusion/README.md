1.5.72 bloom / mist filter checks.
- Diffusion1572Test.renderSamples writes app/build/diffusion/*.ppm (night scene + any PPM in app/build/diffusion-in); sheet.py <dir> <out.jpg> makes a contact sheet.
- DiffusionParity1572Test writes app/build/diffparity/case.json; `NODE_PATH=<playwright node_modules> node diffparity.js app/src/main/java/dev/spektracam/FilmRenderer.kt app/build/diffparity/case.json` runs the preview's DIFF_FS + DBOX_FS in headless WebGL2 (half float, then 8-bit fallback) and prints the error against the CPU maps. 1.5.72: half float ≤ 0.13 % relative.
