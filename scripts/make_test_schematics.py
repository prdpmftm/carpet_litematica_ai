#!/usr/bin/env python3
"""生成用于游戏内测试的 .litematic：打印机行为、安全路径与寻路回归场景。"""
import gzip, os, struct

TAG_BYTE, TAG_INT, TAG_LONG, TAG_STRING, TAG_LIST, TAG_COMPOUND, TAG_LONG_ARRAY = 1, 3, 4, 8, 9, 10, 12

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
        if tag == TAG_BYTE:
            self.b += struct.pack(">b", value)
        elif tag == TAG_INT:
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
def byte_tag(v): return (TAG_BYTE, v)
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

def write_schematic(path, name, size, palette, indices, tile_entities=None):
    sx, sy, sz = size
    bits = max(2, (len(palette) - 1).bit_length())
    if bits == 0: bits = 2
    region = {
        "Position": comp(vec(0, 0, 0)),
        "Size": comp(vec(sx, sy, sz)),
        "BlockStatePalette": lst(TAG_COMPOUND, palette),
        "BlockStates": long_array(long_array_tag_for_indices(indices, bits)),
        "TileEntities": lst(TAG_COMPOUND, tile_entities or []),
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

    # 5) 临时不可达：近处目标被墙挡住，远处目标可达。用于验证 DEFERRED_REACH
    #    在冷却结束后能回来补齐，以及 LAYER_ASC 不会在延后项仍可重试时提前推进。
    size5 = (1, 1, 12)
    palette5 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping5 = {(0, 0, 0): "stone", (0, 0, 11): "stone"}
    indices5 = indices_from_map(size5, mapping5, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_defer.litematic"), "test_defer", size5, palette5, indices5)

    # 6) 头顶阻挡：高目标位于 2 格高屋顶上方，低处目标在屋顶外。用于验证
    #    假人不会在屋顶下反复顶头起跳，会延后高目标并继续打印低处目标。
    size6 = (1, 9, 13)
    palette6 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping6 = {(0, 8, 4): "stone", (0, 0, 12): "stone"}
    indices6 = indices_from_map(size6, mapping6, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_head.litematic"), "test_head", size6, palette6, indices6)

    # 7) 单柱脚手架：高处单目标，配合目标附近的漏斗验证漏斗安全拆除。
    size7 = (1, 8, 1)
    palette7 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping7 = {(0, 7, 0): "stone"}
    indices7 = indices_from_map(size7, mapping7, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_tower.litematic"), "test_tower", size7, palette7, indices7)

    # 8) 成对/预处理：床、门、双格花、伸出活塞 + 活塞头 + moving_piston。
    size8 = (10, 2, 1)
    palette8 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:red_bed", part="foot", facing="east", occupied="false"),
        palette_entry("minecraft:red_bed", part="head", facing="east", occupied="false"),
        palette_entry("minecraft:oak_door", half="lower", facing="east", hinge="left", open="false", powered="false"),
        palette_entry("minecraft:oak_door", half="upper", facing="east", hinge="left", open="false", powered="false"),
        palette_entry("minecraft:sunflower", half="lower"),
        palette_entry("minecraft:sunflower", half="upper"),
        palette_entry("minecraft:piston", facing="east", extended="true"),
        palette_entry("minecraft:piston_head", facing="east", short="false", type="normal"),
        palette_entry("minecraft:moving_piston", facing="east", type="normal"),
    ]
    mapping8 = {
        (0, 0, 0): "bed_foot", (1, 0, 0): "bed_head",
        (3, 0, 0): "door_lower", (3, 1, 0): "door_upper",
        (5, 0, 0): "flower_lower", (5, 1, 0): "flower_upper",
        (7, 0, 0): "piston", (8, 0, 0): "piston_head", (9, 0, 0): "moving_piston",
    }
    indices8 = indices_from_map(size8, mapping8, {
        "air": 0, "bed_foot": 1, "bed_head": 2, "door_lower": 3, "door_upper": 4,
        "flower_lower": 5, "flower_upper": 6, "piston": 7, "piston_head": 8, "moving_piston": 9,
    })
    write_schematic(os.path.join(outdir, "test_pairs.litematic"), "test_pairs", size8, palette8, indices8)

    # 9) 方块实体 NBT：箱子内容与告示牌文本。坐标使用投影局部坐标，与文件格式一致。
    size9 = (3, 1, 1)
    palette9 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:chest", facing="north", type="single", waterlogged="false"),
        palette_entry("minecraft:oak_sign", rotation="0", waterlogged="false"),
    ]
    mapping9 = {(0, 0, 0): "chest", (2, 0, 0): "sign"}
    indices9 = indices_from_map(size9, mapping9, {"air": 0, "chest": 1, "sign": 2})
    chest_items = [{
        "count": int_tag(3),
        "Slot": byte_tag(0),
        "id": str_tag("minecraft:stone"),
    }]
    sign_front = {
        "messages": lst(TAG_STRING, ['{"text":"Carpet"}', '{"text":"Litematica AI"}', "", ""]),
        "color": str_tag("black"),
        "has_glowing_text": byte_tag(0),
    }
    sign_back = {
        "messages": lst(TAG_STRING, ["", "", "", ""]),
        "color": str_tag("black"),
        "has_glowing_text": byte_tag(0),
    }
    tile_entities9 = [
        {
            "id": str_tag("minecraft:chest"), "x": int_tag(0), "y": int_tag(0), "z": int_tag(0),
            "Items": lst(TAG_COMPOUND, chest_items), "components": comp({}),
        },
        {
            "id": str_tag("minecraft:sign"), "x": int_tag(2), "y": int_tag(0), "z": int_tag(0),
            "is_waxed": byte_tag(0), "front_text": comp(sign_front), "back_text": comp(sign_back),
            "components": comp({}),
        },
    ]
    write_schematic(os.path.join(outdir, "test_nbt.litematic"), "test_nbt", size9, palette9, indices9,
                    tile_entities=tile_entities9)

    # 10) 补货回归：三个石头目标，配合容器/潜影盒搜索使用。
    size10 = (3, 1, 1)
    palette10 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping10 = {(0, 0, 0): "stone", (1, 0, 0): "stone", (2, 0, 0): "stone"}
    indices10 = indices_from_map(size10, mapping10, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_restock.litematic"), "test_restock", size10, palette10, indices10)

    # 11) 跑酷回归：目标在 3 格宽缺口对岸，用于验证服务端跑酷起跳。
    size11 = (9, 1, 1)
    palette11 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping11 = {(8, 0, 0): "stone"}
    indices11 = indices_from_map(size11, mapping11, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_parkour.litematic"), "test_parkour", size11, palette11, indices11)

    # 12) 水平脚手架桥回归：目标在 4 格宽缺口对岸，测试桥长上限与回收。
    size12 = (11, 1, 1)
    palette12 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping12 = {(10, 0, 0): "stone"}
    indices12 = indices_from_map(size12, mapping12, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_bridge.litematic"), "test_bridge", size12, palette12, indices12)

    # 13) 铁轨回归：直线/弯道/坡道与动力、探测、激活铁轨，带石头支撑和坡道高端方块。
    size13 = (8, 2, 5)
    palette13 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:rail", shape="north_south", waterlogged="false"),
        palette_entry("minecraft:rail", shape="east_west", waterlogged="false"),
        palette_entry("minecraft:rail", shape="south_east", waterlogged="false"),
        palette_entry("minecraft:rail", shape="ascending_north", waterlogged="false"),
        palette_entry("minecraft:powered_rail", shape="north_south", powered="false", waterlogged="false"),
        palette_entry("minecraft:detector_rail", shape="east_west", powered="false", waterlogged="false"),
        palette_entry("minecraft:activator_rail", shape="north_south", powered="false", waterlogged="false"),
    ]
    mapping13 = {}
    for x in range(8):
        for z in range(5):
            mapping13[(x, 0, z)] = "stone"
    mapping13[(0, 1, 0)] = "rail_ns"
    mapping13[(2, 1, 0)] = "rail_ew"
    mapping13[(4, 1, 0)] = "rail_curve"
    mapping13[(4, 1, 1)] = "rail_ns"
    mapping13[(5, 1, 0)] = "rail_ew"
    mapping13[(0, 1, 1)] = "stone"
    mapping13[(0, 1, 2)] = "rail_slope"
    mapping13[(2, 1, 2)] = "powered"
    mapping13[(4, 1, 2)] = "detector"
    mapping13[(6, 1, 2)] = "activator"
    indices13 = indices_from_map(size13, mapping13, {
        "air": 0, "stone": 1, "rail_ns": 2, "rail_ew": 3, "rail_curve": 4,
        "rail_slope": 5, "powered": 6, "detector": 7, "activator": 8,
    })
    write_schematic(os.path.join(outdir, "test_rails.litematic"), "test_rails", size13, palette13, indices13)

    # 14) 告示牌回归：站立/墙面/天花板悬挂/墙面悬挂，加上旧版 Text1..4 数据。
    size14 = (10, 3, 3)
    palette14 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:oak_sign", rotation="0", waterlogged="false"),
        palette_entry("minecraft:oak_wall_sign", facing="north", waterlogged="false"),
        palette_entry("minecraft:oak_hanging_sign", rotation="0", attached="false", waterlogged="false"),
        palette_entry("minecraft:oak_wall_hanging_sign", facing="north", waterlogged="false"),
    ]
    mapping14 = {}
    for x in range(10):
        for z in range(3):
            mapping14[(x, 0, z)] = "stone"
    mapping14[(0, 1, 0)] = "sign"
    mapping14[(2, 1, 0)] = "wall_sign"
    mapping14[(2, 1, 1)] = "stone"
    mapping14[(4, 1, 0)] = "hanging_sign"
    mapping14[(4, 2, 0)] = "stone"
    mapping14[(6, 1, 0)] = "wall_hanging_sign"
    mapping14[(5, 1, 0)] = "stone"
    mapping14[(7, 1, 0)] = "stone"
    mapping14[(8, 1, 0)] = "sign"
    indices14 = indices_from_map(size14, mapping14, {
        "air": 0, "stone": 1, "sign": 2, "wall_sign": 3,
        "hanging_sign": 4, "wall_hanging_sign": 5,
    })

    def sign_sides(front_lines, back_lines, front_color="black", back_color="black",
                   front_glow=False, back_glow=False):
        return {
            "messages": lst(TAG_STRING, front_lines),
            "color": str_tag(front_color),
            "has_glowing_text": byte_tag(1 if front_glow else 0),
        }, {
            "messages": lst(TAG_STRING, back_lines),
            "color": str_tag(back_color),
            "has_glowing_text": byte_tag(1 if back_glow else 0),
        }

    f0, b0 = sign_sides(
        ['{"text":"Carpet"}', '{"text":"Litematica AI"}', '{"text":"Line 3"}', ''],
        ['{"text":"Back 1"}', '{"text":"Back 2"}', '', ''],
        front_color="red", back_color="blue", front_glow=True)
    f1, b1 = sign_sides(['{"text":"Wall front"}', '', '', ''], ['{"text":"Wall back"}', '', '', ''])
    f2, b2 = sign_sides(['{"text":"Ceiling hanging"}', '', '', ''], ['{"text":"Hanging back"}', '', '', ''])
    f3, b3 = sign_sides(['{"text":"Wall hanging"}', '', '', ''], ['', '', '', ''])
    tile_entities14 = [
        {"id": str_tag("minecraft:sign"), "x": int_tag(0), "y": int_tag(1), "z": int_tag(0),
         "is_waxed": byte_tag(1), "front_text": comp(f0), "back_text": comp(b0), "components": comp({})},
        {"id": str_tag("minecraft:sign"), "x": int_tag(2), "y": int_tag(1), "z": int_tag(0),
         "is_waxed": byte_tag(0), "front_text": comp(f1), "back_text": comp(b1), "components": comp({})},
        {"id": str_tag("minecraft:hanging_sign"), "x": int_tag(4), "y": int_tag(1), "z": int_tag(0),
         "is_waxed": byte_tag(0), "front_text": comp(f2), "back_text": comp(b2), "components": comp({})},
        {"id": str_tag("minecraft:hanging_sign"), "x": int_tag(6), "y": int_tag(1), "z": int_tag(0),
         "is_waxed": byte_tag(0), "front_text": comp(f3), "back_text": comp(b3), "components": comp({})},
        {"id": str_tag("minecraft:sign"), "x": int_tag(8), "y": int_tag(1), "z": int_tag(0),
         "Text1": str_tag('{"text":"Legacy 1"}'), "Text2": str_tag('{"text":"Legacy 2"}'),
         "Text3": str_tag(""), "Text4": str_tag(""),
         "Color": str_tag("green"), "GlowingText": byte_tag(1), "IsWaxed": byte_tag(1),
         "components": comp({})},
    ]
    write_schematic(os.path.join(outdir, "test_signs.litematic"), "test_signs", size14, palette14, indices14,
                    tile_entities=tile_entities14)

    # 15) 当层围挡放水：下层完整水池，上层全平台。验证水源在本层就放，不必等上层建完。
    size15 = (5, 3, 5)
    palette15 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:water", level="0"),
    ]
    mapping15 = {}
    for x in range(5):
        for z in range(5):
            mapping15[(x, 0, z)] = "stone"
            if x in (0, 4) or z in (0, 4):
                mapping15[(x, 1, z)] = "stone"
    mapping15[(2, 1, 2)] = "water"
    for x in range(5):
        mapping15[(x, 2, 0)] = "stone"
    indices15 = indices_from_map(size15, mapping15, {"air": 0, "stone": 1, "water": 2})
    write_schematic(os.path.join(outdir, "test_fluid_layer.litematic"), "test_fluid_layer",
                    size15, palette15, indices15)

    # 16) 放水顺序：水池内部有固体柱、含水楼梯/栅栏、海带/海草。
    size16 = (7, 2, 7)
    palette16 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
        palette_entry("minecraft:water", level="0"),
        palette_entry("minecraft:oak_stairs", facing="east", half="bottom", shape="straight", waterlogged="true"),
        palette_entry("minecraft:oak_fence", north="false", east="false", south="false", west="false",
                      waterlogged="true"),
        palette_entry("minecraft:kelp", age="0"),
        palette_entry("minecraft:seagrass"),
    ]
    mapping16 = {}
    for x in range(7):
        for z in range(7):
            mapping16[(x, 0, z)] = "stone"
            if x in (0, 6) or z in (0, 6):
                mapping16[(x, 1, z)] = "stone"
    mapping16[(3, 1, 3)] = "water"
    mapping16[(2, 1, 3)] = "stone"          # 水内固体柱，必须先于水
    mapping16[(2, 1, 2)] = "waterlogged_stairs"
    mapping16[(4, 1, 2)] = "waterlogged_fence"
    mapping16[(1, 1, 1)] = "kelp"
    mapping16[(5, 1, 5)] = "seagrass"
    indices16 = indices_from_map(size16, mapping16, {
        "air": 0, "stone": 1, "water": 2, "waterlogged_stairs": 3,
        "waterlogged_fence": 4, "kelp": 5, "seagrass": 6,
    })
    write_schematic(os.path.join(outdir, "test_fluid_order.litematic"), "test_fluid_order",
                    size16, palette16, indices16)

    # 17) 多假人大型多层协作：9×5×9 的中空石墙建筑。
    size17 = (9, 5, 9)
    palette17 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping17 = {}
    for x in range(9):
        for z in range(9):
            if x in (0, 8) or z in (0, 8):
                for y in range(5):
                    mapping17[(x, y, z)] = "stone"
    indices17 = indices_from_map(size17, mapping17, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_collab.litematic"), "test_collab", size17, palette17, indices17)

    # 18) 多假人脚手架争抢：三个需要高柱脚手架的目标，集中在 3×3 平面。
    size18 = (3, 8, 3)
    palette18 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping18 = {
        (0, 7, 0): "stone",
        (2, 7, 0): "stone",
        (0, 7, 2): "stone",
    }
    indices18 = indices_from_map(size18, mapping18, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_collab_tower.litematic"), "test_collab_tower",
                    size18, palette18, indices18)

    # 19) 高层楼板塔：10×10×21，每 5 层一块 10×10 石地板，共 5 层。
    # 只保留楼板与中心目标，专门验证“接入塔登楼 → 楼板连续施工 → 中心不空层”。
    height19 = 21
    size19 = (10, height19, 10)
    palette19 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    mapping19 = {}
    for floor_y in (0, 5, 10, 15, 20):
        for x in range(10):
            for z in range(10):
                mapping19[(x, floor_y, z)] = "stone"
    indices19 = indices_from_map(size19, mapping19, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_highrise.litematic"), "test_highrise",
                    size19, palette19, indices19)

    # 20) 单方块目标：用于低矮走廊/深坑/任意地形的精确站位验证。
    size20 = (1, 1, 1)
    palette20 = [
        palette_entry("minecraft:air"),
        palette_entry("minecraft:stone"),
    ]
    indices20 = indices_from_map(size20, {(0, 0, 0): "stone"}, {"air": 0, "stone": 1})
    write_schematic(os.path.join(outdir, "test_one.litematic"), "test_one", size20, palette20, indices20)

if __name__ == "__main__":
    main()
