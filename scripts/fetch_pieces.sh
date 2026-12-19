#!/bin/sh
# Downloads chess.com piece sets used for board recognition.
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIR="$ROOT/app/src/main/assets/pieces"
BASE="https://images.chesscomfiles.com/chess-themes/pieces"
UA="Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
SETS="neo classic wood alpha 8_bit 3d_wood 3d_staunton 3d_plastic 3d_chesskid tournament gothic modern nature sky space tigers dark light cases book neon ocean maya newspaper glass vintage club"
for s in $SETS; do
  mkdir -p "$DIR/$s"
  for p in wp bp wn bn wb bb wr br wq bq wk bk; do
    curl -fsSL -A "$UA" -o "$DIR/$s/$p.png" "$BASE/$s/150/$p.png"
  done
done
echo "pieces fetched to $DIR"
