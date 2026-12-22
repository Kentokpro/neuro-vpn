#!/bin/sh
set -eu
mkdir -p app/src/main/res/font app/src/main/assets
base=https://raw.githubusercontent.com/google/fonts/main/ofl/russoone
curl -fsSL "$base/RussoOne-Regular.ttf" -o app/src/main/res/font/russo.ttf
curl -fsSL "$base/OFL.txt" -o app/src/main/assets/OFL.txt
sha256sum -c <<'HASH'
bc0abcc660bd8b7ad3000ecb2898a27c58a29a50f7ec81652fa12e75148d09df  app/src/main/res/font/russo.ttf
3ac1301549523d9861fedca12871f24e575fbd26d520632fc00ba849b471d275  app/src/main/assets/OFL.txt
HASH
