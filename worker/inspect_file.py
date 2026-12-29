"""Read one local asset. Write validated JSON lines to a private staging file."""
import csv
import hashlib
import json
import sys
from decimal import Decimal
from pathlib import Path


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
            try:
                yield json.loads(line, object_pairs_hook=unique_keys, parse_float=Decimal)
            except ValueError:
                raise ValueError(f"JSONL 第 {index} 行格式错误或字段重复") from None
    else:
        data = json.load(stream, object_pairs_hook=unique_keys, parse_float=Decimal)
        if not isinstance(data, list):
            raise ValueError("JSON 顶层必须是对象数组")
        yield from data


def inspect(path, kind, destination):
    if path.stat().st_size > 12 * 1024 * 1024:
        raise ValueError("结构化文件最大 12 MiB，请拆分后再上传")
    total = missing = duplicate = 0
    seen, fields = set(), None
    with path.open(encoding="utf-8-sig", newline="") as stream, destination.open("w", encoding="utf-8") as out:
        for total, row in enumerate(records(stream, kind), start=1):
            if total > 50000:
                raise ValueError("单个文件最多 50000 条记录")
            if not isinstance(row, dict) or not row or len(row) > 200 or any(not k.strip() for k in row):
                raise ValueError(f"第 {total} 条记录应为含 1 至 200 个有效字段的对象")
            if fields is None:
                fields = set(row)
            if fields != row.keys():
                raise ValueError(f"第 {total} 条记录与首条记录的字段集合不同")
            encoded = canonical(row)
            raw = encoded.encode()
            if len(raw) > 65536:
                raise ValueError(f"第 {total} 条记录序列化后超过 64 KiB")
            digest = hashlib.sha256(raw).digest()
            duplicate += digest in seen
            seen.add(digest)
            missing += any(x is None or (isinstance(x, str) and not x.strip()) for x in row.values())
            out.write(encoded + "\n")
    if not total:
        raise ValueError("文件中没有数据记录")
    return dict(rows=total, missing=missing, duplicates=duplicate)


if __name__ == "__main__":
    try:
        result = inspect(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]))
    except (UnicodeError, csv.Error, json.JSONDecodeError, RecursionError, OverflowError):
        result = {"error": "文件格式、嵌套深度或 UTF-8 编码无效"}
    except ValueError as exc:
        result = {"error": str(exc)[:180]}
    print(json.dumps(result, ensure_ascii=False))
