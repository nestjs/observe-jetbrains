/**
 * Writes src/test/resources/parity.json: what the VS Code extension makes of
 * a set of inputs, which the plugin's tests hold the Kotlin port against.
 * Run with `scripts/parity.sh`, with the observe-vscode repository alongside.
 */
import { writeFileSync } from "node:fs";
import { describeRequest, matchInsights, targetsOf } from "../../observe-vscode/src/insights.js";
import { parseRoutingSetup, parseSource, VERSION_NEUTRAL } from "../../observe-vscode/src/source.js";
import { ago, count, duration, hoverBlocks, lensText, pageOf } from "../../observe-vscode/src/text.js";

const sources = [
  `@Injectable()
export class OrdersService {
  constructor(private readonly repo: Repo) {}
  static create() {}
  get total() { return 1; }
  set total(v) {}
  arrow = async () => {};
  abstract later(): void;
  find(id: string): void;
  find(id: number): void;
  async find(id: any) {}
  private price() {}
  *stream() {}
  ['computed']() {}
  'quoted'() {}
  12() {}
  #hidden() {}
}`,
  `@Entity() class Order { total() { return 1; } }
@Module({}) class AppModule { configure() {} }
@Schema() class Cat { meow() {} }
class CreateOrderDto { id: string; }
export default class { run() {} }
abstract class Base { abstract a(): void; b() {} }
class Accessors { accessor x = 1; get y() { return 1; } }`,
  `const BASE = 'orders'; let notConst = 'x'; const typed = 'typed' as const; const tick = \`tick\`;
@Controller(BASE)
export class OrdersController {
  /** Doc of it. */
  @Get()
  list() {}
  // a line comment
  @UseGuards(Guard)
  @Version("2")
  @Get("export")
  public async exported(@Param('id') id: string) {}
  @Get(":id") one() {}
  @Post(["/:id/refund", "refunds/:id/"]) refund() {}
  @All("any") any() {}
  @Sse('events') events() {}
  @Get(notConst) unreadable() {}
  @Get(typed) typed() {}
  @Get(tick) tick() {}
  @Get(\`a\${1}\`) template() {}
  @Get(\`plain\`) plain() {}
  @Put('it\\'s') escaped() {}
  @nest.Delete('ns') namespaced() {}
  @Get('a') @Post('b') both() {}
  @Version(['1', VERSION_NEUTRAL]) @Head('v') versions() {}
  @Version(V1) @Patch('w') otherFile() {}
  helper() {}
}`,
  `@Controller({ path: ["carts", "baskets"], version: ["1", VERSION_NEUTRAL] })
class CartsController { @Get("items") items() {} }
@Controller() class RootController { @Get() root() {} }
@Controller({ ...shared }) class SpreadController { @Get('x') x() {} }
@Controller({ path }) class ShorthandController { @Get('x') x() {} }
@Controller({ host: 'a.example' }) class HostController { @Get('x') x() {} }
@Controller(Paths.Orders) class ImportedController { @Get('x') x() {} }
@Controller({ path: 'q', version: V }) class VersionElsewhere { @Get('x') x() {} }
@Controller class Bare { @Get x() {} @Post() y() {} }`,
  `function Mixin(Base: any) {
  class Mixed extends Base { run() { class Inner { deep() {} } } }
  return Mixed;
}
namespace Shop { export class Till { open() {} } }
const Expression = class Named { not() {} };
class WithPrivate { #secret = 1; read() { return this.#secret; } }`,
  `class Signatures { a(): void; b?(): void; c() { return { d() {} }; } async *e<T>() {} override f() {} }
declare class Ambient { g(): void; }
interface Shape { h(): void }`,
];
const setups = [
  ``,
  `app.setGlobalPrefix('api');`,
  `app.setGlobalPrefix('/api/'); app.enableVersioning({ type: VersioningType.URI, defaultVersion: ['1', '2'] });`,
  `const P = 'gateway'; async function b() { app.setGlobalPrefix(P, { exclude: ['health'] }); app.enableVersioning(); }`,
  `app.setGlobalPrefix(process.env.PREFIX); app.enableVersioning({ type: VersioningType.HEADER, header: 'v' });`,
  `app.enableVersioning({ type: VersioningType.URI, prefix: false, defaultVersion: VERSION_NEUTRAL });`,
  `app.enableVersioning({ prefix: 'version-', defaultVersion: '3' });`,
  `app.enableVersioning(options);`,
  `app.setGlobalPrefix('v1').enableVersioning({ type: VersioningType.URI, defaultVersion: x });`,
];

const version = (v: unknown) => (v === VERSION_NEUTRAL ? { neutral: true } : v);
const versions = (v: any) =>
  v === undefined ? "nothing" : v === null ? "unreadable" : v.map(version);
const plainClass = (c: any) => ({
  ...c,
  controller: c.controller && { paths: c.controller.paths, versions: versions(c.controller.versions) },
  methods: c.methods.map((m: any) => ({
    ...m,
    routes: m.routes.map((r: any) => ({ ...r, versions: versions(r.versions) })),
  })),
});
const plainSetup = (s: any) => ({
  globalPrefix: s.globalPrefix,
  versioning: s.versioning && {
    prefix: s.versioning.prefix,
    defaultVersions: s.versioning.defaultVersions.map(version),
  },
});
const scope = { projectId: "p", applicationId: "a", range: "1d" } as const;

const numbers = [0, 0.01, 0.04, 0.05, 0.25, 0.42, 1, 1.25, 7, 9.94, 9.95, 9.97, 10, 10.5, 99.94, 99.95, 180.2, 310.4,
  998, 999, 999.4, 999.5, 999.6, 999.7, 1000, 1045, 1900, 4200, 9949, 9950, 12_400, 59_949, 59_950, 90_000, 101_000,
  999_499, 999_500, 999_900, 1_300_000, 999_500_000, 2_450_000_000, 3_600_000, 200_000_000];

const example = `@Controller(['orders', 'o']) class OrdersController { @Get() list() {} @All('x') any() {} }
class OrdersService { create() {} #x = 1; }`;
const targets = targetsOf(
  parseSource(example),
  parseRoutingSetup(""), "");
const route = (o: object) => ({ method: "GET", path: "/orders", requests: 100_800, p50Ms: 41, p95Ms: 180, clientErrors: 0, serverErrors: 0, ...o });
const method = (o: object) => ({ className: "OrdersService", methodKey: "create", calls: 100_800, avgMs: 64, maxMs: 900, ownMs: 4, errors: 0, ...o });
const base = {
  window: { from: "", to: "", minutes: 1440, clampedByPlan: false },
  coverage: { kind: "complete", keepRate: null }, keepRateChanged: false, methods: [] as any[], routes: [] as any[],
};
const details = {
  previousP95Ms: 121,
  errors: [
    { fingerprint: "f", name: "QueryFailedError", message: "![x](https://evil.example/a.png) <img src=x> `", lastSeenAt: "2026-12-16T10:00:00Z" },
    { fingerprint: "g", name: null, message: null, lastSeenAt: "2026-12-12T10:00:00.123Z" },
  ],
  slowestQuery: { statement: "SELECT order_items", system: "pg", durationMs: 1900, requestId: "id/1 +", requestDurationMs: 2100, at: "", amongRequests: 200 },
  unread: [],
};
const answers: any[] = [
  { ...base, routes: [route({ serverErrors: 3, clientErrors: 1 })] },
  { ...base, routes: [route({}), route({ path: "/o", requests: 200_000, p95Ms: 1800, p50Ms: null })] },
  { ...base, routes: [route({ path: "/orders/x", method: null, requests: 1, p95Ms: null, p50Ms: null })], methods: [method({ className: "OrdersController", methodKey: "any" })] },
  { ...base, methods: [method({ errors: 1 })] },
  { ...base, methods: [method({ calls: 1, avgMs: 0.42 })] },
  { ...base, methods: [method({ calls: 6240, errors: 2 })], coverage: { kind: "sampled", keepRate: 0.053 } },
  { ...base, methods: [method({ errors: 2 })], coverage: { kind: "notable-only", keepRate: null } },
  { ...base, methods: [method({})], coverage: { kind: "errors-only", keepRate: null } },
  { ...base, methods: [method({})], keepRateChanged: true },
  { ...base, methods: [method({ errors: 4 })], window: { from: "", to: "", minutes: 4320, clampedByPlan: true } },
  { ...base, methods: [method({ errors: 4 })], window: { from: "", to: "", minutes: 1200, clampedByPlan: true } },
];
// The same handler recorded under several spellings: which of them is the one.
const matchTargets = `@Controller({ path: 'orders', version: ['1', '2'] }) class OrdersController {
  @Get() list() {} @All('any') any() {} @Version(VERSION_NEUTRAL) @Get('plain') plain() {} }`;
const rowSets = [
  ["/api/v1/orders", "/api/v2/orders", "/orders", "/api/orders"],
  ["/v1/orders", "/orders", "/api/orders"],
  ["/api/orders", "/orders"],
  ["/orders"],
  ["/gateway/v1/orders", "/api/v1/orders", "/orders"],
  ["/gateway/orders", "/api/v1/orders"],
  ["/api/v1/orders/any", "/orders/any", "/api/orders/plain", "/v1/orders/plain"],
];
const now = Date.parse("2026-12-16T12:00:00Z");

writeFileSync(process.argv[2]!, JSON.stringify({
  sources: sources.map((text) => ({
    text,
    classes: parseSource(text).map(plainClass),
    requests: setups.map((setup) => ["", "gateway/"].map((prefix) =>
      describeRequest(scope, targetsOf(parseSource(text), parseRoutingSetup(setup), prefix)))),
  })),
  setups: setups.map((text) => ({ text, setup: plainSetup(parseRoutingSetup(text)) })),
  numbers: numbers.map((value) => ({ value, count: count(value), duration: duration(value), ago: ago(value) })),
  texts: answers.flatMap((answer) => (["1h", "1d", "7d"] as const).map((range) => ({
    answer, range,
    insights: matchInsights(targets, answer).map((insight) => ({
      method: insight.target.method.name,
      lens: lensText(insight, answer, range),
      page: pageOf(insight),
      hover: hoverBlocks(insight, answer, range, "orders-api", null, [], now),
      hoverWithDetails: hoverBlocks(insight, answer, range, "orders-api", details as any, ["A note."], now),
    })),
  }))),
  matches: setups.flatMap((setup, at) => ["", "gateway/"].flatMap((prefix) => rowSets.map((paths) => {
    const rows = paths.flatMap((path, i) => [route({ path, requests: i + 1 }), route({ path, method: "POST", requests: 100 + i })]);
    const matched = matchInsights(targetsOf(parseSource(matchTargets), parseRoutingSetup(setup), prefix), { ...base, routes: rows } as any);
    return { setup: at, prefix, rows, matched: matched.map(({ target, routes }) => ({ method: target.method.name, routes: routes.map((r) => `${r.method} ${r.path}`) })) };
  }))),
  matchClasses: parseSource(matchTargets).map(plainClass),
  details, now,
  example: { text: example, classes: parseSource(example).map(plainClass) },
}, null, 1));
