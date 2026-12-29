"""Read one local asset for HarnessDG V2.
Supports:
  - Legacy CLI: inspect_file.py <input> <kind> <output_jsonl>
  - V2 CLI:     inspect_file.py --mode structured|media --input <path> --kind <kind> [--out <jsonl>] [--spec <json>] [--links-out <jsonl>]
Uses Python standard library only.
"""
import argparse
import csv
import hashlib
import json
import struct
import sys
import wave
from decimal import Decimal, InvalidOperation
from pathlib import Path


def _raise_csv_limit():
    limit = min(sys.maxsize, 16 * 1024 * 1024)
    while True:
        try:
            csv.field_size_limit(limit)
            break
        except OverflowError:
            limit //= 2


_raise_csv_limit()


def unique_keys(items):
    obj = dict(items)
    if len(obj) != len(items):
        raise ValueError("JSON 对象包含重复字段")
    return obj


def canonical(value):
    """Stable field order for duplicate checks, preserving JSON decimal precision."""
    if isinstance(value, Decimal):
        if not value.is_finite() or abs(value.as_tuple().exponent) > 10000:
            raise ValueError("小数超出取值范围")
        return str(value)
    if isinstance(value, dict):
        return "{" + ",".join(canonical(k) + ":" + canonical(value[k]) for k in sorted(value)) + "}"
    if isinstance(value, list):
        return "[" + ",".join(canonical(x) for x in value) + "]"
    return json.dumps(value, ensure_ascii=False, allow_nan=False)


def records(stream, kind):
    if kind == "csv":
        reader = csv.reader(stream, strict=True)
        fields = next(reader, [])
        if not fields or any(not k.strip() for k in fields) or len(set(fields)) != len(fields):
            raise ValueError("CSV 表头为空或重复")
        for line in reader:
            if len(line) != len(fields):
                raise ValueError(f"CSV 第 {reader.line_num} 行列数与表头不符")
            yield dict(zip(fields, line))
    elif kind == "jsonl":
        for index, line in enumerate(stream, 1):
            if not line.strip():
                continue
            try:
                yield json.loads(line, object_pairs_hook=unique_keys, parse_float=Decimal)
            except ValueError:
                raise ValueError(f"JSONL 第 {index} 行格式错误或字段重复") from None
    else:
        data = json.load(stream, object_pairs_hook=unique_keys, parse_float=Decimal)
        if not isinstance(data, list):
            raise ValueError("JSON 顶层必须是对象数组")
        yield from data


def _build_dict_lookup(spec):
    lookups = {}
    for dict_code, dsnap in (spec.get("dictionaries") or {}).items():
        active = set()
        disabled = set()
        alias_map = {}
        for item in dsnap.get("items") or []:
            code = item.get("code", "")
            label = item.get("label", "")
            if item.get("status") == "ACTIVE":
                active.add(code)
            else:
                disabled.add(code)
            if label:
                alias_map[label] = code
            aliases = item.get("aliases") or ""
            for a in aliases.replace("，", "|").replace(",", "|").split("|"):
                a = a.strip()
                if a:
                    alias_map[a] = code
        lookups[dict_code] = (active, disabled, alias_map)
    return lookups


def _validate_row_with_spec(row, line_no, spec, dict_lookup, errors, seen_sample_ids, links_out, media_ref_field, sample_id_field):
    fields = spec.get("fields") or []
    for f in fields:
        code = f.get("code")
        if code not in row:
            if f.get("required"):
                errors.append({"line": line_no, "field": code, "code": "MISSING_FIELD", "message": f"缺少必填字段 {code}"})
            continue
        val = row[code]
        is_empty = val is None or (isinstance(val, str) and not val.strip())
        if is_empty:
            if f.get("required"):
                errors.append({"line": line_no, "field": code, "code": "EMPTY_REQUIRED", "message": f"必填字段 {code} 不能为空"})
            continue

        dtype = f.get("data_type", "string")
        num_val = None
        if dtype == "integer":
            try:
                if isinstance(val, bool):
                    raise ValueError()
                s = str(val).strip()
                num_val = Decimal(s)
                if num_val != num_val.to_integral_value():
                    raise ValueError()
            except (ValueError, InvalidOperation):
                errors.append({"line": line_no, "field": code, "code": "TYPE_ERROR", "message": f"字段 {code} 应为整数"})
                continue
        elif dtype == "decimal":
            try:
                if isinstance(val, bool):
                    raise ValueError()
                num_val = Decimal(str(val).strip())
                if not num_val.is_finite():
                    raise ValueError()
            except (ValueError, InvalidOperation):
                errors.append({"line": line_no, "field": code, "code": "TYPE_ERROR", "message": f"字段 {code} 应为数值"})
                continue
        elif dtype == "boolean":
            if not isinstance(val, bool) and str(val).strip().lower() not in ("true", "false", "1", "0"):
                errors.append({"line": line_no, "field": code, "code": "TYPE_ERROR", "message": f"字段 {code} 应为布尔值"})
                continue
        elif dtype == "path":
            s = str(val).replace("\\", "/")
            if s.startswith("/") or ".." in s.split("/"):
                errors.append({"line": line_no, "field": code, "code": "INVALID_PATH", "message": f"路径字段 {code} 非法：{val}"})
                continue

        if num_val is not None:
            min_v = f.get("min_value")
            max_v = f.get("max_value")
            if min_v is not None and num_val < Decimal(str(min_v)):
                errors.append({"line": line_no, "field": code, "code": "OUT_OF_RANGE", "message": f"字段 {code} 小于最小值 {min_v}"})
            if max_v is not None and num_val > Decimal(str(max_v)):
                errors.append({"line": line_no, "field": code, "code": "OUT_OF_RANGE", "message": f"字段 {code} 大于最大值 {max_v}"})

        dict_code = f.get("dict_code")
        if dict_code and dict_code in dict_lookup:
            active, disabled, alias_map = dict_lookup[dict_code]
            sval = str(val).strip()
            if sval not in active:
                if sval in disabled:
                    errors.append({"line": line_no, "field": code, "code": "DICT_DISABLED",
                                   "message": f"字典 {dict_code} 中代码 {sval} 已停用"})
                elif sval in alias_map:
                    errors.append({"line": line_no, "field": code, "code": "DICT_ALIAS_HINT",
                                   "message": f"值 {sval} 不是有效编码，疑似对应 {alias_map[sval]}（请确认后转换）"})
                else:
                    errors.append({"line": line_no, "field": code, "code": "DICT_INVALID",
                                   "message": f"值 {sval} 不在字典 {dict_code} 有效编码内"})

        if f.get("unique_in_subset"):
            key = (code, str(val))
            if key in seen_sample_ids:
                errors.append({"line": line_no, "field": code, "code": "DUPLICATE_KEY",
                               "message": f"字段 {code} 取值重复：{val}"})
            else:
                seen_sample_ids.add(key)

    if links_out is not None and media_ref_field and media_ref_field in row:
        ref = row.get(media_ref_field)
        if isinstance(ref, str) and ref.strip():
            sid = str(row.get(sample_id_field, line_no)) if sample_id_field else str(line_no)
            links_out.write(json.dumps({"sample_id": sid, "ref": ref.strip().replace("\\", "/")}, ensure_ascii=False) + "\n")
            return 1
    return 0


def inspect_structured(path, kind, destination, spec=None, links_dest=None,
                       max_rows=None, max_bytes=None, max_cols=200, max_row_bytes=65536, allow_sparse=False):
    if max_bytes is not None and path.stat().st_size > max_bytes:
        raise ValueError(f"结构化文件最大 {max_bytes // (1024 * 1024)} MiB，请拆分后再上传")
    total = missing = duplicate = links_count = 0
    seen, fields = set(), None
    errors = []
    dict_lookup = _build_dict_lookup(spec) if spec else {}
    media_ref_field = (spec or {}).get("media_ref_field") or ""
    sample_id_field = (spec or {}).get("sample_id_field") or ""
    seen_unique = set()

    encoding = "utf-8-sig"
    if kind == "csv":
        with path.open("rb") as fb:
            raw_probe = fb.read(1024 * 1024)
        try:
            raw_probe.decode("utf-8-sig", errors="strict")
        except UnicodeDecodeError:
            encoding = "gb18030"

    links_handle = links_dest.open("w", encoding="utf-8") if links_dest else None
    try:
        with path.open(encoding=encoding, newline="") as stream, destination.open("w", encoding="utf-8") as out:
            for total, row in enumerate(records(stream, kind), start=1):
                if max_rows is not None and total > max_rows:
                    raise ValueError(f"单个文件最多 {max_rows} 条记录")
                if not isinstance(row, dict) or not row or len(row) > max_cols or any(not k.strip() for k in row):
                    raise ValueError(f"第 {total} 条记录应为含 1 至 {max_cols} 个有效字段的对象")
                if not allow_sparse:
                    if fields is None:
                        fields = set(row)
                    if fields != row.keys():
                        raise ValueError(f"第 {total} 条记录与首条记录的字段集合不同")
                encoded = canonical(row)
                raw = encoded.encode()
                if max_row_bytes is not None and len(raw) > max_row_bytes:
                    raise ValueError(f"第 {total} 条记录序列化后超过 {max_row_bytes // 1024} KiB")
                digest = hashlib.sha256(raw).digest()
                duplicate += digest in seen
                seen.add(digest)
                missing += any(x is None or (isinstance(x, str) and not x.strip()) for x in row.values())
                if spec and len(errors) < 500:
                    links_count += _validate_row_with_spec(
                        row, total, spec, dict_lookup, errors, seen_unique,
                        links_handle, media_ref_field, sample_id_field
                    )
                out.write(encoded + "\n")
    finally:
        if links_handle:
            links_handle.close()

    if not total:
        raise ValueError("文件中没有数据记录")
    result = dict(rows=total, missing=missing, duplicates=duplicate, sample_links_count=links_count)
    if encoding != "utf-8-sig":
        result["encoding"] = encoding
    if errors:
        result["errors"] = errors
    return result


def _parse_webp_dimensions(head):
    if len(head) < 30:
        return None
    chunk = head[12:16]
    if chunk == b"VP8X":
        w = 1 + int.from_bytes(head[24:27], "little")
        h = 1 + int.from_bytes(head[27:30], "little")
        return w, h
    if chunk == b"VP8 " and len(head) >= 30 and head[23:26] == b"\x9d\x01\x2a":
        w = int.from_bytes(head[26:28], "little") & 0x3FFF
        h = int.from_bytes(head[28:30], "little") & 0x3FFF
        return w, h
    if chunk == b"VP8L" and len(head) >= 25 and head[20] == 0x2F:
        b = int.from_bytes(head[21:25], "little")
        w = (b & 0x3FFF) + 1
        h = ((b >> 14) & 0x3FFF) + 1
        return w, h
    return None


def inspect_media(path, kind):
    meta = {}
    try:
        with path.open("rb") as f:
            head = f.read(65536)
        size = path.stat().st_size
        if kind == "image":
            if head.startswith(b"\x89PNG\r\n\x1a\n") and len(head) >= 24:
                w, h = struct.unpack(">II", head[16:24])
                meta = {"width": w, "height": h, "format": "png"}
            elif head.startswith((b"GIF87a", b"GIF89a")) and len(head) >= 10:
                w, h = struct.unpack("<HH", head[6:10])
                meta = {"width": w, "height": h, "format": "gif"}
            elif head.startswith(b"\xff\xd8"):
                i = 2
                while i + 9 < len(head):
                    if head[i] != 0xFF:
                        break
                    marker = head[i + 1]
                    if marker in (0xC0, 0xC1, 0xC2):
                        h, w = struct.unpack(">HH", head[i + 5:i + 9])
                        meta = {"width": w, "height": h, "format": "jpeg"}
                        break
                    seg_len = struct.unpack(">H", head[i + 2:i + 4])[0]
                    i += 2 + seg_len
            elif head.startswith(b"RIFF") and head[8:12] == b"WEBP":
                dims = _parse_webp_dimensions(head)
                if dims:
                    meta = {"width": dims[0], "height": dims[1], "format": "webp"}
            elif head.startswith((b"II*\x00", b"MM\x00*")):
                meta = {"format": "tiff", "bytes": size}
        elif kind == "audio":
            if (head.startswith(b"RIFF") and head[8:12] == b"WAVE") or path.suffix.lower() == ".wav":
                with wave.open(str(path), "rb") as w:
                    frames = w.getnframes()
                    rate = w.getframerate()
                    meta = {
                        "channels": w.getnchannels(),
                        "sample_rate": rate,
                        "duration_sec": round(frames / rate, 3) if rate else 0,
                        "format": "wav",
                    }
            elif head.startswith(b"fLaC"):
                meta = {"format": "flac", "bytes": size}
            elif head.startswith(b"OggS"):
                meta = {"format": "ogg", "bytes": size}
            elif head.startswith(b"ID3") or (len(head) >= 2 and head[0] == 0xFF and (head[1] & 0xE0) == 0xE0):
                meta = {"format": "mp3", "bytes": size}
        elif kind == "video":
            if len(head) >= 12 and head[4:8] == b"ftyp":
                meta = {"format": "mp4", "bytes": size}
            elif head.startswith(b"\x1a\x45\xdf\xa3"):
                meta = {"format": "webm", "bytes": size}
        elif kind == "text":
            meta = {"bytes": size}
            if head.startswith(b"%PDF-"):
                meta["format"] = "pdf"
        else:
            if head.startswith(b"%PDF-"):
                meta = {"format": "pdf", "bytes": size}
            elif len(head) >= 132 and head[128:132] == b"DICM":
                meta = {"format": "dicom", "bytes": size}
            elif head.startswith(b"PAR1"):
                meta = {"format": "parquet", "bytes": size}
            elif head.startswith(b"ARROW1"):
                meta = {"format": "arrow", "bytes": size}
    except Exception:
        meta = {}
    return {"metadata": meta}


def inspect(path, kind, destination, spec=None):
    """Backward-compatible helper for unit tests."""
    return inspect_structured(path, kind, destination, spec=spec, max_rows=50000, max_bytes=12 * 1024 * 1024)


def main():
    if len(sys.argv) == 4 and not sys.argv[1].startswith("--"):
        try:
            result = inspect(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]))
        except (UnicodeError, csv.Error, json.JSONDecodeError, RecursionError, OverflowError):
            result = {"error": "文件格式、嵌套深度或 UTF-8 编码无效"}
        except ValueError as exc:
            result = {"error": str(exc)[:180]}
        print(json.dumps(result, ensure_ascii=False))
        return

    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=["structured", "media"], required=True)
    parser.add_argument("--input", required=True)
    parser.add_argument("--kind", required=True)
    parser.add_argument("--out")
    parser.add_argument("--spec")
    parser.add_argument("--links-out")
    parser.add_argument("--max-rows", type=int)
    parser.add_argument("--max-bytes", type=int)
    parser.add_argument("--max-cols", type=int, default=2000)
    parser.add_argument("--max-row-bytes", type=int, default=4 * 1024 * 1024)
    parser.add_argument("--allow-sparse", action="store_true")
    args = parser.parse_args()

    try:
        if args.mode == "media":
            result = inspect_media(Path(args.input), args.kind)
        else:
            spec = json.loads(Path(args.spec).read_text(encoding="utf-8")) if args.spec else None
            links = Path(args.links_out) if args.links_out else None
            result = inspect_structured(
                Path(args.input), args.kind, Path(args.out),
                spec=spec, links_dest=links,
                max_rows=args.max_rows, max_bytes=args.max_bytes,
                max_cols=args.max_cols, max_row_bytes=args.max_row_bytes,
                allow_sparse=args.allow_sparse,
            )
    except (UnicodeError, csv.Error, json.JSONDecodeError, RecursionError, OverflowError):
        result = {"error": "文件格式、嵌套深度或 UTF-8 编码无效"}
    except ValueError as exc:
        result = {"error": str(exc)[:240]}
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
