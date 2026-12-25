#!/usr/bin/env python3
"""生成两个用于单元/游戏内测试的 .litematic：小平台（含楼梯方向）与观察者链。"""
import gzip, os, struct

TAG_INT, TAG_LONG, TAG_STRING, TAG_LIST, TAG_COMPOUND, TAG_LONG_ARRAY = 3, 4, 8, 9, 10, 12

class Nbt:
    def __init__(self):
        self.b = bytearray()

    def u8(self, v): self.b += struct.pack(">B", v & 0xFF)
    def i16(self, v): self.b += struct.pack(">h", v)
    def i32(self, v): self.b += struct.pack(">i", v)

    def string(self, s):
        raw = s.encode("utf-8")
        self.b += struct.pack(">H", len(raw)) + raw

    def payload(self, tag, value):
        if tag == TAG_INT:
            self.i32(value)
        elif tag == TAG_LONG:
            self.b += struct.pack(">q", value)
        elif tag == TAG_STRING:
            self.string(value)
        elif tag == TAG_LIST:
            element_tag, items = value
            self.u8(element_tag)
            self.i32(len(items))
            for item in items:
                self.payload(element_tag, item)
        elif tag == TAG_COMPOUND:
            for key, (child_tag, child) in value.items():
                self.u8(child_tag)
                self.string(key)
                self.payload(child_tag, child)
            self.u8(0)
        elif tag == TAG_LONG_ARRAY:
            self.i32(len(value))
            for v in value:
                self.b += struct.pack(">q", v)
        else:
            raise ValueError(tag)

    def root(self, name, compound):
        self.u8(TAG_COMPOUND)
        self.string(name)
        self.payload(TAG_COMPOUND, compound)
        return bytes(self.b)

def int_tag(v): return (TAG_INT, v)
def long_tag(v): return (TAG_LONG, v)
def str_tag(v): return (TAG_STRING, v)
def comp(v): return (TAG_COMPOUND, v)
def lst(element_tag, items): return (TAG_LIST, (element_tag, items))
def long_array(values): return (TAG_LONG_ARRAY, values)

def vec(x, y, z):
    return {"x": int_tag(x), "y": int_tag(y), "z": int_tag(z)}

def palette_entry(name, **props):
    entry = {"Name": str_tag(name)}
    if props:
        entry["Properties"] = comp({k: str_tag(v) for k, v in props.items()})
    return entry

def long_array_tag_for_indices(indices, bits):
    total_bits = len(indices) * bits
    words = [0] * ((total_bits + 63) // 64)
    mask = (1 << bits) - 1
    for index, value in enumerate(indices):
        start = index * bits
        start_word = start >> 6
        start_offset = start & 63
        words[start_word] |= (value & mask) << start_offset
        if start_offset + bits > 64:
            words[start_word + 1] |= (value & mask) >> (64 - start_offset)
        # 转换为有符号 64 位
    return [w - (1 << 64) if w >= (1 << 63) else w for w in words]

def write_schematic(path, name, size, palette, indices):
    sx, sy, sz = size
    bits = max(2, (len(palette) - 1).bit_length())
    if bits == 0: bits = 2
    region = {
        "Position": comp(vec(0, 0, 0)),
        "Size": comp(vec(sx, sy, sz)),
        "BlockStatePalette": lst(TAG_COMPOUND, palette),
        "BlockStates": long_array(long_array_tag_for_indices(indices, bits)),
        "TileEntities": lst(TAG_COMPOUND, []),
        "Entities": lst(TAG_COMPOUND, []),
        "PendingBlockTicks": lst(TAG_COMPOUND, []),
        "PendingFluidTicks": lst(TAG_COMPOUND, []),
    }
    root = {
        "Version": int_tag(7),
        "SubVersion": int_tag(1),
        "MinecraftDataVersion": int_tag(4671),
        "Metadata": comp({
            "Name": str_tag(name),
            "Author": str_tag("carpet_litematica_ai test"),
            "Description": str_tag("generated for in-game printer tests"),
            "RegionCount": int_tag(1),
            "TotalBlocks": int_tag(sum(1 for i in indices if i != 0)),
            "TotalVolume": int_tag(sx * sy * sz),
            "EnclosingSize": comp(vec(sx, sy, sz)),
        }),
        "Regions": comp({"Test": comp(region)}),
    }
    raw = Nbt().root("", root)
    with gzip.open(path, "wb") as f:
        f.write(raw)
    print(path, "size", size, "palette", len(palette), "bits", bits, "blocks", sum(1 for i in indices if i != 0))

def indices_from_map(size, mapping, palette_index):
    sx, sy, sz = size
    out = []
    for y in range(sy):
        for z in range(sz):
            for x in range(sx):
                out.append(palette_index.get(mapping.get((x, y, z), "air"), 0))
    return out

def main():
    outdir = os.environ.get("SCHEM_OUT", os.path.join(os.path.dirname(os.path.abspath(__file__)), "out"))
    os.makedirs(outdir, exist_ok=True)

    # 1) 3x2x3 平台：底层石砖平台，上层一端是朝东的下半砖楼梯
    size = (3, 2, 3)
    palette = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:oak_stairs", facing="east", half="bottom", shape="straight", waterlogged="false"),
        palette_entry("minecraft:glass"),
    ]
    mapping = {}
    for x in range(3):
        for z in range(3):
            mapping[(x, 0, z)] = "stone"
    mapping[(1, 1, 1)] = "oak_stairs"
    mapping[(0, 1, 0)] = "glass"
    indices = indices_from_map(size, mapping, {"air": 0, "stone": 1, "oak_stairs": 2, "glass": 3})
    write_schematic(os.path.join(outdir, "test_small.litematic"), "test_small", size, palette, indices)

    # 2) 侦测器链：两个侦测器互相面对形成环（应产生 single-trigger 警告），并带石砖基座
    size2 = (4, 1, 3)
    palette2 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:observer", facing="east", powered="false"),
        palette_entry("minecraft:observer", facing="west", powered="false"),
        palette_entry("minecraft:redstone_lamp", lit="false", waterlogged="false"),
    ]
    mapping2 = {}
    for x in range(4):
        mapping2[(x, 0, 0)] = "stone"
    mapping2[(0, 0, 1)] = "observer_e"
    mapping2[(1, 0, 1)] = "observer_w"
    mapping2[(2, 0, 1)] = "lamp"
    mapping2[(1, 0, 2)] = "stone"
    indices2 = indices_from_map(size2, mapping2, {"air": 0, "stone": 1, "observer_e": 2, "observer_w": 3, "lamp": 4})
    write_schematic(os.path.join(outdir, "test_observer_cycle.litematic"), "test_observer_cycle", size2, palette2, indices2)

    # 3) 水盆：四个侧面用三个石头 + 一个侦测器围住，水放在中心。
    #    侦测器优先级低于水和石头，且水模拟会发现“侦测器这一格尚未就位”，
    #    所以水会先被 DEFERRED，等侦测器放好后才安全。
    size3 = (3, 1, 3)
    palette3 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:water", level="0"),
        palette_entry("minecraft:observer", facing="north", powered="false"),
    ]
    mapping3 = {
        (1, 0, 0): "observer",
        (0, 0, 1): "stone",
        (2, 0, 1): "stone",
        (1, 0, 1): "water",
        (1, 0, 2): "stone",
    }
    indices3 = indices_from_map(size3, mapping3, {"air": 0, "stone": 1, "water": 2, "observer": 3})
    write_schematic(os.path.join(outdir, "test_water_defer.litematic"), "test_water_defer", size3, palette3, indices3)

    # 4) 支撑依赖：墙上的火把贴在旁边石头上；假人离火把更近时也不能先放火把。
    size4 = (2, 1, 1)
    palette4 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:wall_torch", facing="east"),
    ]
    mapping4 = {(0, 0, 0): "stone", (1, 0, 0): "wall_torch"}
    indices4 = indices_from_map(size4, mapping4, {"air": 0, "stone": 1, "wall_torch": 2})
    write_schematic(os.path.join(outdir, "test_support.litematic"), "test_support", size4, palette4, indices4)

if __name__ == "__main__":
    main()
