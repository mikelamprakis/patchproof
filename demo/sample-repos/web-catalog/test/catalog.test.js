import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { byCategory, exportCatalog } from "../src/catalog.js";

const products = [
  { name: "Lamp", category: "home" },
  { name: "Cable", category: "electronics" },
  { name: "Chair", category: "home" },
];

test("groups products by category and sorts them by name", () => {
  assert.deepEqual(byCategory(products).home.map((p) => p.name), ["Chair", "Lamp"]);
});

test("writes the catalog to a new folder", () => {
  assert.equal(JSON.parse(readFileSync(exportCatalog(products), "utf8")).electronics[0].name, "Cable");
});
