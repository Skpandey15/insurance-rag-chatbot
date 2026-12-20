#!/usr/bin/env bash
# Downloads the cross-encoder used by the answer gate (about 24 MB) into models/ and verifies it byte for byte.
# Source: Hugging Face, Xenova/ms-marco-MiniLM-L-6-v2 (ONNX export of the MS MARCO MiniLM-L6 cross-encoder, int8).
# The app also runs without these files (it falls back to the key-word rule), so this is optional.
set -euo pipefail
cd "$(dirname "$0")/.."
DIR=models/xenova-ms-marco-minilm-l6-v2
BASE=https://huggingface.co/Xenova/ms-marco-MiniLM-L-6-v2/resolve/main
MODEL_SHA=e9d8ebf845c413e981c175bfe49a3bfa9b3dcce2a3ba54875ee5df5a58639fbe
TOK_SHA=d241a60d5e8f04cc1b2b3e9ef7a4921b27bf526d9f6050ab90f9267a1f9e5c66
mkdir -p "$DIR"
[ -f "$DIR/model_quantized.onnx" ] || curl -fsSL -o "$DIR/model_quantized.onnx" "$BASE/onnx/model_quantized.onnx"
[ -f "$DIR/tokenizer.json" ]       || curl -fsSL -o "$DIR/tokenizer.json" "$BASE/tokenizer.json"
echo "$MODEL_SHA  $DIR/model_quantized.onnx" | shasum -a 256 -c -
echo "$TOK_SHA  $DIR/tokenizer.json"         | shasum -a 256 -c -
