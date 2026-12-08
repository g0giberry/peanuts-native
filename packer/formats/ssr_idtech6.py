# id Tech 6 \x05SER .index/.pindex and .resources/.patch archives (DOOM): GLSLC .sb shader bundles, raw-deflated when csz != sz.
# A reader of shader_split.py: shader_readers.py has the contract and the order.
import re
import struct
import zlib

IDTECH6_SER = b'\x05SER'
MAGICS = ()
JOB = IDTECH6_SER
_IDX_RE = re.compile(r'^(.*?)(?:_(\d+)\.pindex|\.pindex|\.index)$')


def parse_index(d):
    """Parse an id Tech 6 \\x05SER index buffer -> [(epath, off, sz, csz, pnum)] or raise ValueError on truncation/malformed data."""
    if len(d) < 36 or d[:4] != IDTECH6_SER or struct.unpack_from('>I', d, 4)[0] != len(d) - 32:
        raise ValueError('not a valid \\x05SER index')
    count = struct.unpack_from('>I', d, 32)[0]
    pos = 36
    entries = []
    for _ in range(count):
        if pos + 8 > len(d): raise ValueError(f'truncated \\x05SER entry at {pos}')
        pos += 4
        l1 = struct.unpack_from('<I', d, pos)[0]; pos += 4 + l1
        if pos + 4 > len(d): raise ValueError(f'truncated \\x05SER string 2 at {pos}')
        l2 = struct.unpack_from('<I', d, pos)[0]; pos += 4 + l2
        if pos + 4 > len(d): raise ValueError(f'truncated \\x05SER string 3 at {pos}')
        l3 = struct.unpack_from('<I', d, pos)[0]; pos += 4
        if pos + l3 + 21 > len(d): raise ValueError(f'truncated \\x05SER path/meta at {pos}')
        epath = d[pos:pos + l3].decode('latin1'); pos += l3
        off, sz, csz, _, pnum = struct.unpack_from('>QIIIB', d, pos); pos += 21
        entries.append((epath, off, sz, csz, pnum))
    if pos != len(d): raise ValueError(f'unexpected \\x05SER index length {pos} != {len(d)}')
    return entries


def jobs(files, parts=64, open_fn=open):
    """id Tech 6 resource archives (DOOM: .resources/.patch/_NNN.patch indexed by \\x05SER .index/.pindex). Reads the newest index of each group,
    selects *.sb shader bundles, and splits each archive's entries into up to parts jobs. -> (jobs, taken paths)."""
    by_rel = {r: (p, r) for p, r in files}
    groups = {}
    for p, r in files:
        m = _IDX_RE.match(r)
        if not m: continue
        prefix, num = m.group(1), m.group(2)
        ver = int(num) if num is not None else (1 if r.endswith('.pindex') else 0)
        groups.setdefault(prefix, []).append((ver, p, r))
    out, taken = [], set()
    for prefix, idxs in groups.items():
        data_re = re.compile(r'^' + re.escape(prefix) + r'(?:\.resources|\.patch|_(\d+)\.patch)$')
        data_files = {}
        for r, pr in by_rel.items():
            m = data_re.match(r)
            if not m: continue
            pnum = int(m.group(1)) if m.group(1) is not None else (1 if r.endswith('.patch') else 0)
            data_files[pnum] = pr
        if not data_files: continue
        _, ip, ir = max(idxs, key=lambda x: x[0])
        with open_fn(ip, 'rb') as f:
            head = f.read(4)
            if head != IDTECH6_SER: continue
            d = head + f.read()
        try: parsed = parse_index(d)
        except ValueError as x: print(f'[RED] /{ir}: {x}; not scanned', flush=True); continue
        by_data = {}
        for epath, off, sz, csz, pnum in parsed:
            if epath.endswith('.sb') and sz > 0 and pnum in data_files:
                by_data.setdefault(data_files[pnum], []).append((epath, off, sz, csz))
        for _, ip2, _ in idxs: taken.add(ip2)
        for dp, _ in data_files.values(): taken.add(dp)
        for (dp, dr), ents in sorted(by_data.items()):
            ents.sort(key=lambda e: e[1])
            step = max(sum((e[3] or e[2]) for e in ents) / parts, 1)
            cur, acc = [], 0
            for e in ents:
                cur.append(e); acc += e[3] or e[2]
                if acc >= step: out.append((dp, dr, (IDTECH6_SER, tuple(cur)))); cur, acc = [], 0
            if cur: out.append((dp, dr, (IDTECH6_SER, tuple(cur))))
    return out, taken


def shaders(ss, path, rel, ents, out):
    """A range of id Tech 6 .sb shader bundles from a .resources/.patch archive, raw-deflated when csz != sz and csz != 0."""
    with ss.open(path, 'rb') as f:
        for nm, off, sz, csz in ents:
            read_sz = csz if csz else sz
            f.seek(off); raw = f.read(read_sz)
            if len(raw) != read_sz:
                print(f'[RED] /{rel}#{nm}: short read {len(raw)} != {read_sz}; not scanned', flush=True); continue
            try: dec = raw if (csz == 0 or csz == sz) else zlib.decompressobj(-15).decompress(raw, sz + 1)
            except zlib.error as x:
                print(f'[RED] /{rel}#{nm}: {x}; not scanned', flush=True); continue
            if len(dec) != sz:
                print(f'[RED] /{rel}#{nm}: inflated size {len(dec)} != {sz}; not scanned', flush=True); continue
            out += ss.glslc_shaders(dec, f'/{rel}#{nm}', need=False)


def scan(ss, path, rel, head, args, found, trees):
    shaders(ss, path, rel, args[2][1], found)
    return rel, ss.uniq_keys(found), ss.var_pairs(found), trees
