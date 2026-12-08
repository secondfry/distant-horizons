"""Run the packaged distance hook with in-memory level and config adapters, then DH's real SQL."""

import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import json
import re
import sys
import sqlite3

API = "com.seibel.distanthorizons.api"
CORE = "com.seibel.distanthorizons.core"
PROVIDER = CORE + ".file.fullDatafile.V2"
PLAN = API + ".enums.worldGeneration"
LEVEL = API + ".interfaces.world"
WRAPPER = CORE + ".wrapperInterfaces.world"
GEN = API + ".interfaces.override.worldGenerator"
INJECT = CORE + "api.DependencyInjection"
CONFIG = CORE + ".config"
HERE = Path(__file__).resolve().parent


def statement(source, field):
    declaration = source.split(f"String {field} =", 1)[1].split("public ", 1)[0]
    declaration = declaration.replace("this.getTableName()", '"FullData"')
    return "".join(json.loads(value) for value in re.findall(r'"(?:[^"\\]|\\.)*"', declaration))


def main():
    jar = Path(sys.argv[1]).resolve()
    modified = [CORE + ".file.fullDatafile.V2.FullDataUpdatePropagatorV2",
                CORE + ".render.QuadTree.LodQuadTree", CORE + ".level.ClientLevelModule"]
    backend = "com.seibel.distanthorizons.common.wrappers.worldGeneration.DhInternalServerGenerator"
    code = subprocess.check_output(["javap", "-cp", jar, "-c", "-p", backend], text=True)
    entry = code.split("public void generateChunksViaInternalServer(", 1)[1].split("runValidation:", 1)[0]
    ops = [line.strip() for line in entry.splitlines() if re.match(r"^\s*\d+:", line)]
    assert len(ops) == 7 and "aload_1" in ops[0] and "generatorMode:" in ops[1], ops
    assert "getstatic" in ops[2] and "INTERNAL_SERVER:" in ops[2], ops
    assert "if_acmpeq" in ops[3] and ops[3].split()[-1] == ops[5].split(":")[0], ops
    assert "return" in ops[4] and "aload_0" in ops[5], ops
    print("PASS: only explicit INTERNAL_SERVER reaches backend validation and chunk requests")
    for cls in modified:
        code = subprocess.check_output(["javap", "-cp", jar, "-c", "-p", cls], text=True)
        if cls.endswith("ClientLevelModule"):
            assert code.count("RadiusScope.afterResize:") == 1
        else:
            assert code.count("RadiusScope.regenerationDistance:") == 1
            assert "WorldGenUtil.getMaxRegenDistanceInBlocks:" not in code
        if cls.endswith("LodQuadTree"):
            for name, expected in (("submit", 1), ("estimate", 1), ("allowRegeneration", 2)):
                assert code.count("RadiusScope." + name + ":") == expected

    with TemporaryDirectory() as tmp:
        work = Path(tmp)
        sources = []

        def source(pkg, name, body):
            path = work / pkg.replace(".", "/") / (name + ".java")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("package " + pkg + ";\n" + body, encoding="utf-8")
            sources.append(str(path))

        source(PLAN, "EDhApiGeneratorPlan", "public enum EDhApiGeneratorPlan {CHUNKS_ONLY,SURFACE_ONLY}")
        source(LEVEL, "IDhApiLevelWrapper", "public interface IDhApiLevelWrapper {}")
        source(WRAPPER, "ILevelWrapper", f"public interface ILevelWrapper extends {LEVEL}.IDhApiLevelWrapper {{}}")
        source(GEN, "IDhApiWorldGenerator", "public interface IDhApiWorldGenerator {}")
        source("seedgen", "RwgRoughAddon", f"""public class RwgRoughAddon {{
            public static class Generator implements {GEN}.IDhApiWorldGenerator {{}} }}""")
        source(INJECT, "WorldGeneratorInjector", f"""public class WorldGeneratorInjector {{
            public static final WorldGeneratorInjector INSTANCE = new WorldGeneratorInjector();
            public {GEN}.IDhApiWorldGenerator generator;
            public {GEN}.IDhApiWorldGenerator get({LEVEL}.IDhApiLevelWrapper level) {{return generator;}} }}""")
        source(CONFIG + ".types", "ConfigEntry", """public class ConfigEntry {
            public Object value; public Object get() { return value; } }""")
        source(CONFIG, "Config", f"""public class Config {{
            public static class Client {{public static class Advanced {{public static class Graphics {{
            public static class Quality {{ public static final {CONFIG}.types.ConfigEntry lodChunkRenderDistanceRadius
                = new {CONFIG}.types.ConfigEntry(); }} }} }} }} }}""")
        source(CORE + ".util", "WorldGenUtil", """public class WorldGenUtil {public static int configured;
            public static int getMaxRegenDistanceInBlocks() {return configured;} }""")
        source(CORE + ".pos.blockPos", "DhBlockPos2D", "public class DhBlockPos2D {public int x,z;}")
        source(CORE + ".pos", "DhSectionPos", """public class DhSectionPos {
            public interface IPrimitiveLongConsumer {boolean accept(long pos);}
            public static int getMinCornerBlockX(long p) {return (int)p*16;}
            public static int getMinCornerBlockZ(long p) {return 0;}
            public static int getBlockWidth(long p) {return 64;} }""")
        source(CORE + ".generation.tasks", "DataSourceRetrievalResult", "public class DataSourceRetrievalResult {}")
        source(CORE + ".render.QuadTree", "LodQuadTree", f"""public class LodQuadTree {{
            public {CORE}.pos.blockPos.DhBlockPos2D getCenterBlockPos() {{return new {CORE}.pos.blockPos.DhBlockPos2D();}} }}""")
        source(CORE + ".level", "ClientLevelModule", f"""public class ClientLevelModule {{
            public static class ClientRenderState {{
                public int viewDiameterInBlocks = 4096*32;
                public final {CORE}.render.QuadTree.LodQuadTree quadtree = new {CORE}.render.QuadTree.LodQuadTree();
                public static int getViewDiameterInBlocks() {{return 32*32;}} }} }}""")
        source(PROVIDER, "FullDataSourceProviderV2", f"""public class FullDataSourceProviderV2 {{
            protected {WRAPPER}.ILevelWrapper levelWrapper; public {PLAN}.EDhApiGeneratorPlan plan;
            public long estimate; public boolean regen;
            public final java.util.Set<Long> waiting = new java.util.HashSet<>();
            public void removeRetrievalRequestIf({CORE}.pos.DhSectionPos.IPrimitiveLongConsumer p)
                {{waiting.removeIf(k -> p.accept(k));}}
            public void setEstimatedRemainingRetrievalChunkCount(long n) {{estimate=n;}}
            public void setCanRegenerate(boolean value) {{regen=value;}}
            public java.util.concurrent.CompletableFuture<?> queuePositionForRetrieval(Long p)
                {{waiting.add(p); return new java.util.concurrent.CompletableFuture<>();}}
            public {PLAN}.EDhApiGeneratorPlan getGeneratorPlan() {{return plan;}} }}""")
        source(PROVIDER, "Replay", f"""import {INJECT}.*; import {CONFIG}.*; import {PLAN}.*;
            import {CORE}.util.*; import {GEN}.*;
            public class Replay {{
                public static void main(String[] args) {{
                    FullDataSourceProviderV2 p = new FullDataSourceProviderV2();
                    p.plan = EDhApiGeneratorPlan.CHUNKS_ONLY;
                    WorldGeneratorInjector.INSTANCE.generator = new seedgen.RwgRoughAddon.Generator();
                    WorldGenUtil.configured = -1;
                    for (int radius : new int[]{{4096,32}}) {{
                        Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.value = radius;
                        System.out.println(RadiusScope.regenerationDistance(p));
                    }}
                    var old = (java.util.concurrent.ThreadPoolExecutor)java.util.concurrent.Executors.newFixedThreadPool(1);
                    var current = (java.util.concurrent.ThreadPoolExecutor)java.util.concurrent.Executors.newFixedThreadPool(1);
                    try {{
                        RadiusScope.submit(p,840L,old); RadiusScope.submit(p,-33L,old);
                        RadiusScope.estimate(p,16,old); old.shutdownNow();
                        RadiusScope.afterResize(p,new {CORE}.level.ClientLevelModule.ClientRenderState());
                        if(!p.waiting.equals(java.util.Set.of(-33L)) || p.estimate!=0) throw new AssertionError("resize");
                        if(RadiusScope.submit(p,860L,old)!=null) throw new AssertionError("retired submit");
                        RadiusScope.estimate(p,16,old); RadiusScope.allowRegeneration(p,true,old);
                        if(p.estimate!=0 || p.regen) throw new AssertionError("retired publication");
                        RadiusScope.submit(p,4L,current); RadiusScope.estimate(p,32,current);
                        if(!p.waiting.equals(java.util.Set.of(-33L,4L)) || p.estimate!=32)
                            throw new AssertionError("replacement producer");
                    }} finally {{old.shutdownNow();current.shutdownNow();}}
                    WorldGenUtil.configured = 80;
                    if (RadiusScope.regenerationDistance(p) != 80) throw new AssertionError("narrower distance");
                    WorldGenUtil.configured = -1;
                    p.plan = EDhApiGeneratorPlan.SURFACE_ONLY;
                    if (RadiusScope.regenerationDistance(p) != -1) throw new AssertionError("surface plan");
                    p.plan = EDhApiGeneratorPlan.CHUNKS_ONLY;
                    WorldGeneratorInjector.INSTANCE.generator = new IDhApiWorldGenerator() {{}};
                    if (RadiusScope.regenerationDistance(p) != -1) throw new AssertionError("other generator");
                    WorldGeneratorInjector.INSTANCE.generator = null;
                    if (RadiusScope.regenerationDistance(p) != -1) throw new AssertionError("absent generator");
                }}
            }}""")
        subprocess.run(["javac", "-proc:none", "-cp", jar, "-d", work, *sources], check=True)
        distances = subprocess.check_output(
            ["java", "-Xmx64m", "-Djava.awt.headless=true", "-cp", str(work) + os.pathsep + str(jar),
             PROVIDER + ".Replay"], text=True).splitlines()
        assert distances == ["65536", "512"], distances

    source_tree = HERE.parent / "coreSubProjects/core/src/main/java/com/seibel/distanthorizons/core"
    repo = (source_tree / "sql/repo/FullDataSourceV2Repo.java").read_text(encoding="utf-8")
    db = sqlite3.connect(":memory:")
    db.execute("CREATE TABLE FullData(DetailLevel, PosX, PosZ, Regenerate)")
    db.executemany("INSERT INTO FullData VALUES(0, ?, 0, 1)", [(1,), (215,)])
    for cutoff, expected in zip(map(int, distances), [[1, 215], [1]]):
        rows = db.execute(statement(repo, "getRegenPositionsToUpdateSql"), (0, 0, cutoff, 10))
        assert [r[1] for r in rows] == expected
        count, = db.execute(statement(repo, "getRegenChunkCountLimitedSql"), (0, 0, cutoff)).fetchone()
        assert count == len(expected) * 16, count  # Each detail-zero section covers 4 × 4 chunks.
        print(f"packaged hook: cutoff={cutoff}, eligible_chunk_X={[x*4 for x in expected]}, overlay_DB={count}")
    print("PASS: producer retirement, boundary overlap, replacement submission, both SQL call sites, and generator scope")


if __name__ == "__main__":
    main()
