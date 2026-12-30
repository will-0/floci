#!/bin/sh
# Reads a PNG, JPEG, TIFF or PDF from its pixels, as Textract does, and prints one word per line,
# tab-separated: page, line, left, top, width, height (fractions of the page), confidence and text,
# in reading order. A PDF's hidden text layer is never read: it can differ from what the page shows.
# Floci runs it with `sh -c` in a container holding Tesseract, Poppler and fonts, and it removes the
# document it was given.
set -eu -o pipefail
# One thread a page: Floci reads pages side by side, and OpenMP threads that compete for cores spin.
export OMP_THREAD_LIMIT=1
document=$1
work=$(mktemp -d)
trap 'rm -rf "$work" "$document"' EXIT

ocr() {
  tesseract "$1" - --psm 3 tsv 2>/dev/null | awk -F'\t' -v first="$2" '
    $1 == 1 { width = $9; height = $10 }
    $1 == 5 && $12 ~ /[^ ]/ {
      printf "%d\t%d.%d.%d\t%.6f\t%.6f\t%.6f\t%.6f\t%.2f\t%s\n", first + $2 - 1, $3, $4, $5,
        $7 / width, $8 / height, $9 / width, $10 / height, $11, $12
    }'
}

if [ "$(head -c 5 "$document")" != "%PDF-" ]; then
  ocr "$document" 1
  exit
fi
pages=$(pdfinfo "$document" 2>/dev/null | awk '/^Pages:/ { print $2 }')
for page in $(seq "${pages:?}"); do
  pdftoppm -q -f "$page" -l "$page" -r 300 -gray -png -singlefile "$document" "$work/page"
  ocr "$work/page.png" "$page"
done
