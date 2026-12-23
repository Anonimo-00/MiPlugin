// Fuente de verdad compartida por el selector de cambios y la suite en vivo.
//
// `HdfullProvider` no tiene verificador Node porque necesita una cuenta
// privada. Sus pruebas JVM siguen incluidas en la lista de modulos.
export const moduleProviders = new Map([
  ["AutoGestorPlugin", []],
  ["CinecalidadProvider", ["cinecalidad"]],
  ["DlnaCasterPlugin", []],
  ["FlixCornProvider", ["flixcorn"]],
  ["FlixLatamProvider", ["flixlatam"]],
  ["GnulaProvider", ["gnula"]],
  ["HdfullProvider", []],
  ["LatanimeProvider", ["latanime"]],
  ["PelisPlusHDProvider", ["pelisplushd"]],
  ["PelispediaProvider", []],
  ["PlaylistsPlugin", []],
  ["SeriesLanProvider", ["serieslan"]],
  ["SoloLatinoProvider", ["sololatino"]],
  ["TimeFixPlugin", []],
  ["VerGnulaProvider", ["gnulaone"]],
  ["VerPeliculasUltraProvider", ["verpeliculasultra"]],
]);

export const allModules = [...moduleProviders.keys()];

export const verifiedProviders = [
  "cinecalidad",
  "flixcorn",
  "flixlatam",
  "gnula",
  "gnulaone",
  "latanime",
  "pelisplushd",
  "serieslan",
  "sololatino",
  "verpeliculasultra",
];
