#!/usr/bin/env bash
# Downloads the person-name recogniser (about 110 MB) into models/ and verifies it byte for byte. OPTIONAL: it is used only when
# app.redaction.names.enabled is true (off by default). CI does not fetch it, so the tests that need the real model skip themselves there.
# Source: Hugging Face, Xenova/bert-base-NER (ONNX export of dslim/bert-base-NER, int8 quantised; licence MIT). Files and sizes:
#   onnx/model_quantized.onnx  108,952,255 bytes   sha256 below = the value Hugging Face publishes for the file (its LFS object id)
#   tokenizer.json                 668,923 bytes   sha256 below was computed here after the file's git blob id matched Hugging Face's
#   config.json                        999 bytes   same (the label list lives here: O, B/I-MISC, B/I-PER, B/I-ORG, B/I-LOC)
# MODEL_DIR can be set to verify a copy somewhere else (used by the test of this script).
set -euo pipefail
cd "$(dirname "$0")/.."
DIR=${MODEL_DIR:-models/xenova-bert-base-ner}
BASE=https://huggingface.co/Xenova/bert-base-NER/resolve/main
MODEL_SHA=caaee70a5518ec7f9e46e5308fcc9263a8c227703a9ce46cf61c69a552349648
TOK_SHA=343989712a36cd8b253efeaf8baf6a08b9d2583f78e395e83832e8ee9f8d8ee1
CONFIG_SHA=a73a2eccc921bbdea95a94b49a157d3694b5c2abbae7a6f3000e14404a9c31a8
mkdir -p "$DIR"
[ -f "$DIR/model_quantized.onnx" ] || curl -fsSL -o "$DIR/model_quantized.onnx" "$BASE/onnx/model_quantized.onnx"
[ -f "$DIR/tokenizer.json" ]       || curl -fsSL -o "$DIR/tokenizer.json" "$BASE/tokenizer.json"
[ -f "$DIR/config.json" ]          || curl -fsSL -o "$DIR/config.json" "$BASE/config.json"
echo "$MODEL_SHA  $DIR/model_quantized.onnx" | shasum -a 256 -c -
echo "$TOK_SHA  $DIR/tokenizer.json"         | shasum -a 256 -c -
echo "$CONFIG_SHA  $DIR/config.json"         | shasum -a 256 -c -
