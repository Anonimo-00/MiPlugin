// Genera el conjunto publicable de forma INCREMENTAL.
//
// En vez de recompilar y volver a publicar todo (como hacia
// prepare-build.mjs + publish), este mezclador solo toca lo que cambio:
//
//   - modulos CAMBIADOS: su .cs3 nuevo (version nueva y hash real);
//   - modulos SIN cambiar: la entrada se conserva tal cual (version y hash
//     viejos) y su .cs3 se arrastra desde el directorio de builds, validando
//     que los bytes publicados son los mismos (si cambiaron sin recompilar,
//     es un error y para la publicacion);
//   - modulos NUEVOS (no estaban publicados): la entrada se arma desde su
//     build.gradle.kts y el .cs3 generado;
//   - modulos BORRADOS: se les quita la entrada del manifiesto.
//
// El directorio de salida queda completo y autoconsistente (todos los .cs3 +
// plugins.json + repo.json), asi que validate-build.mjs se le puede aplicar
// directamente. Las URLs del manifiesto las fija despues pin-build.mjs al
// commit de artefactos (aqui solo se pone el formato con cache busting).
//
// Uso:
//   PLUGIN_VERSION=7 node tools/merge-manifest.mjs \
//     <plugins.json previo o "->" si es el primero> \
//     <directorio builds con los .cs3 publicados> \
//     <raiz del codigo fuente> \
//     <directorio de salida> \
//     <modulos cambiados, separados por comas o espacios>

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const args = process.argv.slice(2);
if (args.length < 5) {
  console.error(
    "Uso: merge-manifest.mjs <previo.json|-> <buildsDir> <srcRoot> <salidaDir> <cambiadosCsv>",
  );
  process.exit(1);
}
const [previousArg, buildsDir, srcRoot, outputDir, changedArg] = args;
const repository = process.env.GITHUB_REPOSITORY || "Anonimo-00/MiPlugin";
const version = Number(process.env.PLUGIN_VERSION || 0);
if (!Number.isInteger(version) || version <= 0) {
  console.error("Se necesita PLUGIN_VERSION entero positivo en el entorno");
  process.exit(1);
}

const changed = new Set(
  changedArg.split(/[,\s]+/).map((name) => name.trim()).filter(Boolean),
);

const readList = (file) => {
  if (!file || file === "-" || !fs.existsSync(file)) return [];
  return JSON.parse(fs.readFileSync(file, "utf8").replace(/^\uFEFF/, ""));
};
const previous = readList(previousArg);

// Modulos que existen en el codigo (carpeta con build.gradle.kts).
const modulesOnDisk = fs
  .readdirSync(srcRoot, { withFileTypes: true })
  .filter((entry) => entry.isDirectory())
  .map((entry) => entry.name)
  .filter((name) => fs.existsSync(path.join(srcRoot, name, "build.gradle.kts")));

// .cs3 generados por Gradle (<modulo>/build/<internalName>.cs3).
const artifacts = new Map();
for (const module of modulesOnDisk) {
  const buildDir = path.join(srcRoot, module, "build");
  if (!fs.existsSync(buildDir)) continue;
  for (const entry of fs.readdirSync(buildDir)) {
    if (entry.endsWith(".cs3")) {
      artifacts.set(entry.slice(0, -".cs3".length), path.join(buildDir, entry));
    }
  }
}

const sha256File = (file) =>
  crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex");

const copyWithHash = (source, destination, internalName) => {
  fs.copyFileSync(source, destination);
  const hash = sha256File(destination);
  return {
    fileHash: `sha256-${hash}`,
    fileSize: fs.statSync(destination).size,
    hash,
  };
};

// Lectura minima del bloque cloudstream {} para modulos nuevos (los campos
// estaticos que no viven en el manifiesto previo).
const parseGradleBlock = (module) => {
  const text = fs.readFileSync(path.join(srcRoot, module, "build.gradle.kts"), "utf8");
  const pick = (regex) => (text.match(regex) || [])[1]?.trim();
  const quoted = (regex) => {
    const value = pick(regex);
    return value ? value.replace(/\\"/g, '"') : undefined;
  };
  const list = (regex) => {
    const block = (text.match(regex) || [])[1];
    if (!block) return undefined;
    const items = block
      .split(",")
      .map((item) => item.trim().replace(/^"|"$/g, ""))
      .filter(Boolean);
    return items.length ? items : undefined;
  };
  const statusRaw = pick(/status\s*=\s*(\d+)/);
  return {
    description: quoted(/description\s*=\s*"((?:[^"\\]|\\.)*)"/) || module,
    language: quoted(/language\s*=\s*"([^"]*)"/) || "es",
    status: statusRaw ? Number(statusRaw) : 1,
    iconUrl: quoted(/iconUrl\s*=\s*"([^"]*)"/),
    tvTypes: list(/tvTypes\s*=\s*listOf\(([^)]*)\)/),
    authors: list(/authors\s*=\s*listOf\(([^)]*)\)/) || ["Anonimo-00"],
  };
};

fs.rmSync(outputDir, { recursive: true, force: true });
fs.mkdirSync(outputDir, { recursive: true });

const merged = [];
const seen = new Set();
let rebuilt = 0;
let carried = 0;
let added = 0;
let dropped = 0;

// 1) Entradas ya publicadas: se conservan en su orden.
for (const item of previous) {
  seen.add(item.internalName);
  if (!modulesOnDisk.includes(item.internalName)) {
    dropped++;
    console.log(`- ${item.internalName}: el modulo ya no existe, se quita su entrada`);
    continue;
  }
  if (!changed.has(item.internalName)) {
    // Sin cambios: se arrastra el .cs3 publicado, validando su hash.
    const published = path.join(buildsDir, `${item.internalName}.cs3`);
    if (!fs.existsSync(published)) {
      throw new Error(
        `Falta el artefacto publicado ${item.internalName}.cs3 en ${buildsDir}`,
      );
    }
    const hash = sha256File(published);
    if (item.fileHash !== `sha256-${hash}`) {
      throw new Error(
        `El artefacto publicado de ${item.internalName} no coincide con su hash ` +
          "(cambio sin recompilar): publicacion bloqueada",
      );
    }
    fs.copyFileSync(published, path.join(outputDir, `${item.internalName}.cs3`));
    merged.push({ ...item });
    carried++;
    continue;
  }
  // Cambiado: necesita su .cs3 nuevo.
  const artifact = artifacts.get(item.internalName);
  if (!artifact) {
    throw new Error(
      `El modulo ${item.internalName} cambio pero no genero su .cs3 ` +
        `(ejecuta :${item.internalName}:make)`,
    );
  }
  const destination = path.join(outputDir, `${item.internalName}.cs3`);
  const { fileHash, fileSize, hash } = copyWithHash(artifact, destination, item.internalName);
  merged.push({
    ...item, // campos estaticos del manifiesto previo
    version,
    fileHash,
    fileSize,
    url:
      `https://raw.githubusercontent.com/${repository}/builds/` +
      `${item.internalName}.cs3?v=${hash}`,
  });
  rebuilt++;
}

// 2) Modulos nuevos que no estaban publicados.
for (const module of modulesOnDisk) {
  if (seen.has(module)) continue;
  const artifact = artifacts.get(module);
  if (!artifact) {
    console.log(`- ${module}: modulo nuevo sin .cs3 generado (no se compilo), se omite`);
    continue;
  }
  const destination = path.join(outputDir, `${module}.cs3`);
  const { fileHash, fileSize, hash } = copyWithHash(artifact, destination, module);
  const statics = parseGradleBlock(module);
  merged.push({
    fileHash,
    apiVersion: 1,
    repositoryUrl: `https://github.com/${repository}`,
    fileSize,
    ...statics,
    version,
    internalName: module,
    url:
      `https://raw.githubusercontent.com/${repository}/builds/` +
      `${module}.cs3?v=${hash}`,
    name: module,
  });
  added++;
}

const repoJson = path.join(srcRoot, "repo.json");
if (fs.existsSync(repoJson)) {
  fs.copyFileSync(repoJson, path.join(outputDir, "repo.json"));
}
fs.writeFileSync(
  path.join(outputDir, "plugins.json"),
  JSON.stringify(merged, null, 4) + "\n",
  "utf8",
);

console.log(
  `Manifiesto mezclado: ${rebuilt} recompilados, ${carried} arrastrados, ` +
    `${added} nuevos, ${dropped} fuera (${merged.length} en total)`,
);
if (merged.length === 0) {
  console.error("El manifiesto mezclado esta vacio: no hay nada publicable");
  process.exit(1);
}