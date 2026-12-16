import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import _ from "lodash";
import mkdirp from "mkdirp";

export function byCategory(products) {
  return _.mapValues(_.groupBy(products, "category"), (list) => _.sortBy(list, "name"));
}

export function exportCatalog(products, root = mkdtempSync(join(tmpdir(), "catalog-"))) {
  const folder = join(root, "export", "json");
  mkdirp.sync(folder);
  const file = join(folder, "catalog.json");
  writeFileSync(file, JSON.stringify(byCategory(products), null, 2));
  return file;
}
