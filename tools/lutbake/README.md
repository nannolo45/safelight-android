# Film LUT bake (1.3.9)

The film LUTs in `app/src/main/assets/film/<print|scan>/<srgb|p3>/<stock>.lut` are baked from spektrafilm 0.3.4
(https://github.com/andreavolpato/spektrafilm, commit 3bb2c2d, GPLv3 code, CC BY-SA 4.0 data) in spektrafilm's LUT mode
(per-pixel stages only), with Safelight's own input encoding:

- input: linear sRGB primaries, film frame (mid-grey 0.18); code = (log2(x/0.18) + 7) / 13, linear toe to black below
  −6 stops (`Lut.encodeIn`). 33³.
- output: sRGB or Display P3, encoded.
- `print` = the optical print as spektrafilm renders it; `scan` = the same with spektrafilm's scanner black/white
  correction (paper black and white placed by the scanner, mid-grey kept).
- Double-X is no longer in spektrafilm: `doublex.py` resamples the 0.3.3 bake (from the 1.3.8 source) into the new
  input, and maps its black/white like the colour stocks for the scan finish.

Steps (Python 3.13, spektrafilm installed from its repository):

    python -I bake.py -7 6 33 OUTDIR/<finish>/<srgb|p3> <print|scan> film:print:id:<srgb|p3> …
    python -I doublex.py <old cube>,<new cube>,<print|scan> …
    python -I tobin.py OUTDIR app/src/main/assets/film
    python -I ref.py app/src/test/resources/portra400.cube app/src/test/resources/ref.txt   # test reference

Stock → print pairs are in `Stocks.kt`.

## 1.3.11: two-stage colour stocks

    python -I bake2.py 33 OUTDIR/<finish>/<srgb|p3> <scan|print> film:print:id:<srgb|p3> …   # writes SFL4 .lut directly
    python -I cmp2.py OUTDIR/scan/srgb/portra400.lut <1.3.10 single-stage cube>              # chain vs single bake

SFL4 = negative (scene light → cmy_film density code, density = dMin + code·(dMax − dMin)) + print table (density
code → output, scan mapping of bake_scan2.py included). Double-X keeps its SFL3 single table.

## 1.4.0: slides and Vision3 50D / 200T

    python -I bake_slide.py 33 OUTDIR/<srgb|p3> fujifilm_provia_100f:provia100f:<srgb|p3> fujifilm_velvia_100:velvia100:<…> \
        kodak_ektachrome_100:ektachrome100:<…> kodak_kodachrome_64:kodachrome64:<…>      # same file in print/ and scan/
    python -I bake2.py 33 OUTDIR/<finish>/<srgb|p3> <scan|print> kodak_vision3_50d:kodak_2383:vision50d:<…> kodak_vision3_200t:kodak_2383:vision200t:<…>

Slides are positives: spektrafilm's io.scan_film (the transparency scanned, no print), two-stage SFL4 like the negatives
(density falls with exposure), white set on the clear film at 0.90 linear (WHITE). Push/pull and print filtration act on
the density code between the stages (Lut.develop); their direction is measured on each print table.

## 1.4.7: Verita 200D, Portra 800 push 1/2, real Double-X and Tri-X

Verita 200D and the measured Portra 800 push profiles are on main (3bb2c2d), baked like the other negatives:

    python -I bake2.py 33 OUTDIR/<finish>/<srgb|p3> <scan|print> kodak_verita_200d:kodak_2383:verita200d:<…> \
        kodak_portra_800_push1:kodak_portra_endura:portra800p1:<…> kodak_portra_800_push2:kodak_portra_endura:portra800p2:<…>

B&W comes from the experimental branch (28bf883, July 2026: single-channel B&W pipeline, Double-X 5222 + 2302 print,
Tri-X 7266 reversal). Check it out in a separate worktree and run bake_bw.py with PYTHONPATH=<worktree>/src (no -I):

    PYTHONPATH=…/sf-exp/src python bake_bw.py 33 OUTDIR/<finish>/<srgb|p3> <scan|print> kodak_doublex:kodak_2302:doublex:<…> kodak_trix:slide:trix:<…>

The one density channel is written to all three codes and the print table reads their mean, so grain and filtration
between the stages stay neutral. doublex.py (the 0.3.3 resample) is no longer used.

## 1.5.189: twelve films from Negs' profiles

Profiles (CC BY-SA 4.0) from https://github.com/noahhaasis/negs (1eeef54, `data/profiles`): Fotufilm / MUAStudio Inc. and
Noah Haasis. Copy them, `ilford_mgrc_deluxe_grade2`, `data/filters/neutral_print_filters.json` and `data/presets/couplers.toml`
into the experimental worktree (28bf883) under `src/spektrafilm/data`, then for each finish and colour space:

    PYTHONPATH=<worktree>/src python bake_negs.py OUTDIR/<finish>/<srgb|p3> <scan|print> <srgb|p3> kind:film:paper:id[:minutes] …

    bw    (ilford_mgrc_deluxe_grade2)       kodak_trix400_d76_8min 8, ilford_hp5_plus 6.5, ilford_fp4_plus 8, ilford_delta_3200 9,
                                            kodak_tmax_100 6, fujifilm_acros_100_ii 7
    slide (-)                               fujifilm_velvia_50, fujifilm_astia_100f, kodak_kodachrome_25
    neg   (fujifilm_crystal_archive_typeii) fujifilm_pro_160s, fujifilm_superia_1600
    neg   (kodak_portra_endura)             kodak_portra_400vc

Negatives also get their tables for the other papers. Baking Double-X this way gives the shipped file exactly. Pro 160NS's own
profile has a strong colour crossover between shadows and highlights, so the Pro 160NS look uses Pro 160S.

The colour films use the coupler strengths of spektrafilm main (`COUPLERS` in bake_negs.py), like every other shipped stock: the
experimental branch's own presets are about 1.5× stronger, and the new films came out far more saturated than the rest. With main's
values, Velvia 100, Kodachrome 64, Provia, Portra 400 and X-TRA 400 baked here land 6–11 levels (mean) from the shipped files.

## 1.5.190: lab scanner looks

    python -I bake_labscan.py ../../app/src/main/assets/film <spektrafilm main profiles>,<negs profiles>

Frontier and Noritsu style tables for every colour negative (SFP1, used like another paper: ids `frontier`, `noritsu`). Needs numpy only.
Our own model and tuning; see the script's header.
