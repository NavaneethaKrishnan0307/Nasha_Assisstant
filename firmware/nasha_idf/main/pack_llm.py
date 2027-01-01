import struct
import sys
from pathlib import Path

def align256(n: int) -> int:
    return (n + 255) & ~255

def main() -> None:
    if len(sys.argv) != 4:
        print("Usage: pack_llm.py <stories.bin> <tok.bin> <out.bin>", file=sys.stderr)
        sys.exit(2)
    model_path = Path(sys.argv[1])
    tok_path = Path(sys.argv[2])
    out_path = Path(sys.argv[3])

    model = model_path.read_bytes()
    tok = tok_path.read_bytes()

    model_off = 256
    tok_off = align256(model_off + len(model))
    total = tok_off + len(tok)

    if total > 0x200000:
        print(f"ERROR: packed llm.bin ({total} B) exceeds 2 MB partition", file=sys.stderr)
        sys.exit(1)

    buf = bytearray(total)
    struct.pack_into("<4sIIII", buf, 0, b"NLLM", model_off, len(model), tok_off, len(tok))
    buf[model_off:model_off + len(model)] = model
    buf[tok_off:tok_off + len(tok)] = tok

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(buf)
    print(f"Packed {out_path} ({len(buf)} B): model@{model_off:#x} ({len(model)} B), tok@{tok_off:#x} ({len(tok)} B)")

if __name__ == "__main__":
    main()
