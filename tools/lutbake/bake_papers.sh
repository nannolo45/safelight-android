#!/bin/bash
# fin cs
FIN=$1; CS=$2
A=/tmp/sl/w96/app/src/main/assets/film
declare -A FILM=( [portra160]=kodak_portra_160 [portra400]=kodak_portra_400 [portra800]=kodak_portra_800 [portra800p1]=kodak_portra_800_push1 [portra800p2]=kodak_portra_800_push2 [ektar100]=kodak_ektar_100 [gold200]=kodak_gold_200 [ultramax400]=kodak_ultramax_400 [c200]=fujifilm_c200 [pro400h]=fujifilm_pro_400h [xtra400]=fujifilm_xtra_400 [vision50d]=kodak_vision3_50d [vision250d]=kodak_vision3_250d [vision200t]=kodak_vision3_200t [vision500t]=kodak_vision3_500t [verita200d]=kodak_verita_200d )
declare -A DEF=( [portra160]=kodak_portra_endura [portra400]=kodak_portra_endura [portra800]=kodak_portra_endura [portra800p1]=kodak_portra_endura [portra800p2]=kodak_portra_endura [ektar100]=kodak_supra_endura [gold200]=kodak_supra_endura [ultramax400]=kodak_supra_endura [c200]=fujifilm_crystal_archive_typeii [pro400h]=fujifilm_crystal_archive_typeii [xtra400]=fujifilm_crystal_archive_typeii [vision50d]=kodak_2383 [vision250d]=kodak_2383 [vision200t]=kodak_2383 [vision500t]=kodak_2383 [verita200d]=kodak_2383 )
declare -A PAP=( [portraendura]=kodak_portra_endura [supra]=kodak_supra_endura [ultra]=kodak_ultra_endura [premier]=kodak_endura_premier [edge]=kodak_ektacolor_edge [crystal]=fujifilm_crystal_archive_typeii [p2383]=kodak_2383 [p2393]=kodak_2393 )
cd /tmp/sl/w96/tools/lutbake
for pid in "${!PAP[@]}"; do
  mkdir -p /tmp/pap/out/$FIN/$CS/$pid
  jobs=()
  for sid in "${!FILM[@]}"; do
    [ "${DEF[$sid]}" == "${PAP[$pid]}" ] && continue
    jobs+=("${FILM[$sid]}:${DEF[$sid]}:${PAP[$pid]}:$sid:$pid")
  done
  /tmp/sfvenv/bin/python -I bake_paper.py 25 $A /tmp/pap/out/$FIN/$CS/$pid $FIN $CS "${jobs[@]}" 2>&1 | grep -v Warning
done
echo DONE $FIN $CS
