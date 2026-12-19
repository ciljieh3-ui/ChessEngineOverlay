#!/bin/sh
# Downloads the chess.com "neo" piece set used for board recognition.
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIR="$ROOT/app/src/main/assets/pieces"
BASE="https://images.chesscomfiles.com/chess-themes/pieces/neo/150"
UA="Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
mkdir -p "$DIR"
for p in wp bp wn bn wb bb wr br wq bq wk bk; do
  curl -fsSL -A "$UA" -o "$DIR/$p.png" "$BASE/$p.png"
done
echo "pieces fetched to $DIR"
