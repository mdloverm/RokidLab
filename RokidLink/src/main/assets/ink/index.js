import initInkWasm, {
  InkWebView as RawInkWebView,
  InkWebWorkerHost as RawInkWebWorkerHost,
  get_bundle_version as getInkBundleVersionFromWasm,
  get_version as getInkVersionFromWasm,
  parse_aix_manifest_bytes as parseAixManifestBytesFromWasm,
  parse_aix_manifest_files as parseAixManifestFilesFromWasm,
  satisfies_engine as satisfiesInkEngineFromWasm,
  set_web_audio_assets as setWebAudioAssets,
} from './pkg/ink_web.js';
import {
  clearInkRequestInterceptor as clearInkRequestInterceptorBridge,
  fetchWithInkRequestInterceptor,
  setInkRequestInterceptor as setInkRequestInterceptorBridge,
} from './env.js';

/** Host operations grouped by service namespace; values are native protocol names. */
export const InkHostOperation = Object.freeze({
  Conversation: Object.freeze({
    UpdateContext: 'conversation.updateContext',
    SendMessage: 'conversation.sendMessage',
    SendCard: 'conversation.sendCard',
    UpdateCard: 'conversation.updateCard',
  }),
  Tools: Object.freeze({ Call: 'tools.call' }),
  Resources: Object.freeze({ List: 'resources.list', Read: 'resources.read' }),
});

// Pulling is independent of rendering and never calls a Provider inside WASM.
function validateTelemetryProvider(provider) {
  if (provider != null && typeof provider.onBatch !== 'function')
    throw new TypeError('`telemetryProvider.onBatch` must be a function.');
}

class TelemetryDelivery {
  #raw;
  #provider;
  #timer;
  #state = { busy: false };
  constructor(raw, provider) {
    validateTelemetryProvider(provider);
    this.#raw = raw;
    this.#provider = provider;
    this.#timer = setInterval(() => this.flush(), 250);
    this.#timer.unref?.();
  }
  flush() {
    const provider = this.#provider;
    const state = this.#state;
    if (!provider || state.busy || typeof this.#raw?.consumeTelemetryBatchJson !== 'function')
      return;
    const json = this.#raw.consumeTelemetryBatchJson();
    if (!json) return;
    state.busy = true;
    try {
      // Only the small admission state is retained by an unresolved Host promise.
      Promise.resolve(provider.onBatch(JSON.parse(json)))
        .catch((error) => {
          console.error('Ink telemetry provider failed', error);
        })
        .finally(() => {
          state.busy = false;
        });
    } catch (error) {
      state.busy = false;
      console.error('Ink telemetry provider failed', error);
    }
  }
  close() {
    clearInterval(this.#timer);
    this.#raw = null;
    this.#provider = null;
  }
}

let bindingsPromise;
let configuredNavigatorHost = null;
let previewAppSequence = 0;
const WINDOW_OPEN_TARGETS = new Set(['_blank', '_current', '_widget']);

function getDefaultScaleFactor() {
  return Number(globalThis.devicePixelRatio || 1);
}

function normalizeScaleFactor(value) {
  const numericValue = Number(value);
  if (Number.isFinite(numericValue) && numericValue > 0) {
    return numericValue;
  }

  const defaultScaleFactor = getDefaultScaleFactor();
  if (Number.isFinite(defaultScaleFactor) && defaultScaleFactor > 0) {
    return defaultScaleFactor;
  }

  return 1;
}

function normalizeScriptExecutionOptions(options = {}) {
  if (options === null || typeof options !== 'object' || Array.isArray(options)) {
    throw new TypeError('`scriptExecution` must be an options object.');
  }
  const value = options.timeoutMs === undefined ? 2000 : options.timeoutMs;
  if (!Number.isSafeInteger(value) || value < 0) {
    throw new RangeError('`scriptExecution.timeoutMs` must be a non-negative safe integer.');
  }
  const instantWorkerTimeoutMs =
    options.instantWorkerTimeoutMs === undefined ? 30000 : options.instantWorkerTimeoutMs;
  if (!Number.isSafeInteger(instantWorkerTimeoutMs) || instantWorkerTimeoutMs <= 0) {
    throw new RangeError(
      '`scriptExecution.instantWorkerTimeoutMs` must be a positive safe integer.',
    );
  }
  return { timeoutMs: value, instantWorkerTimeoutMs };
}

function normalizeAppFps(value) {
  const numericValue = Math.trunc(Number(value));
  if (Number.isFinite(numericValue) && numericValue > 0) {
    return numericValue;
  }
  return 60;
}

function normalizeFiniteNumber(value, fallback = 0) {
  const numericValue = Number(value);
  return Number.isFinite(numericValue) ? numericValue : fallback;
}

function normalizeOptionalFiniteNumber(value) {
  if (value == null) {
    return null;
  }
  const numericValue = Number(value);
  return Number.isFinite(numericValue) ? numericValue : null;
}

function normalizeOptionalPositiveInteger(value) {
  if (value == null) {
    return null;
  }
  const numericValue = Math.trunc(Number(value));
  return Number.isFinite(numericValue) && numericValue > 0 ? numericValue : null;
}

function normalizeOptionalPositiveNumber(value) {
  if (value == null) {
    return null;
  }
  const numericValue = Number(value);
  return Number.isFinite(numericValue) && numericValue > 0 ? numericValue : null;
}

function normalizeOptionalNavigatorHostField(value, fieldName) {
  if (value == null) {
    return null;
  }
  if (typeof value !== 'string') {
    throw new TypeError(`\`navigatorHost.${fieldName}\` must be a string when provided.`);
  }
  const normalized = value.trim();
  return normalized ? normalized : null;
}

function normalizeOptionalNavigatorHostLanguages(value) {
  if (value == null) {
    return [];
  }
  if (!Array.isArray(value)) {
    throw new TypeError('`navigatorHost.languages` must be an array when provided.');
  }
  return value
    .map((entry, index) => {
      if (typeof entry !== 'string') {
        throw new TypeError(`\`navigatorHost.languages[${index}]\` must be a string.`);
      }
      return entry.trim();
    })
    .filter(Boolean);
}

function normalizeNavigatorPlatformService(value) {
  if (value == null) {
    return null;
  }
  if (typeof value !== 'object' || Array.isArray(value)) {
    throw new TypeError('`navigatorHost.platformService` must be an object when provided.');
  }
  const normalized = {
    region: normalizeOptionalNavigatorHostField(value.region, 'platformService.region'),
    environment: normalizeOptionalNavigatorHostField(
      value.environment,
      'platformService.environment',
    ),
    host: normalizeOptionalNavigatorHostField(value.host, 'platformService.host'),
  };
  return normalized.region || normalized.environment || normalized.host ? normalized : null;
}

function normalizeNavigatorHostFields(
  serialNumber,
  platform,
  arch,
  languages,
  region,
  platformService,
) {
  const normalized = {
    serialNumber: normalizeOptionalNavigatorHostField(serialNumber, 'serialNumber'),
    platform: normalizeOptionalNavigatorHostField(platform, 'platform'),
    arch: normalizeOptionalNavigatorHostField(arch, 'arch'),
    languages: normalizeOptionalNavigatorHostLanguages(languages),
    region: normalizeOptionalNavigatorHostField(region, 'region'),
    platformService: normalizeNavigatorPlatformService(platformService),
  };

  if (
    !normalized.serialNumber &&
    !normalized.platform &&
    !normalized.arch &&
    normalized.languages.length === 0 &&
    !normalized.region &&
    !normalized.platformService
  ) {
    return null;
  }

  return normalized;
}

export function configNavigatorHost(
  serialNumber = null,
  platform = null,
  arch = null,
  languages = null,
  region = null,
  platformService = null,
) {
  configuredNavigatorHost = normalizeNavigatorHostFields(
    serialNumber,
    platform,
    arch,
    languages,
    region,
    platformService,
  );
}

function ensureFetch(fetchImpl) {
  const resolved = fetchImpl || globalThis.fetch;
  if (typeof resolved !== 'function') {
    throw new Error('A fetch implementation is required for VFS loading.');
  }
  return resolved;
}

function trimTrailingSlash(value) {
  return value.replace(/\/+$/, '');
}

function ensureLeadingSlash(value) {
  if (!value) {
    return '/';
  }
  return value.startsWith('/') ? value : `/${value}`;
}

function normalizeBaseUrl(baseUrl) {
  if (typeof baseUrl !== 'string' || !baseUrl.trim()) {
    throw new Error('`baseUrl` must be a non-empty string.');
  }
  return trimTrailingSlash(baseUrl.trim());
}

function cloneUint8Array(value) {
  if (value instanceof Uint8Array) {
    return new Uint8Array(value);
  }
  if (ArrayBuffer.isView(value)) {
    return new Uint8Array(
      value.buffer.slice(value.byteOffset, value.byteOffset + value.byteLength),
    );
  }
  if (value instanceof ArrayBuffer) {
    return new Uint8Array(value.slice(0));
  }
  return null;
}

function toBundleBytes(filePath, value) {
  if (typeof value === 'string') {
    return new TextEncoder().encode(value);
  }

  const cloned = cloneUint8Array(value);
  if (cloned) {
    return cloned;
  }

  throw new TypeError(
    `Unsupported bundle file payload for \`${filePath}\`. Expected string, ArrayBuffer, or Uint8Array.`,
  );
}

function getEntries(files) {
  if (files instanceof Map) {
    return Array.from(files.entries());
  }
  if (Array.isArray(files)) {
    return files;
  }
  if (files && typeof files === 'object') {
    return Object.entries(files);
  }
  throw new TypeError('`files` must be a Map, entry array, or plain object.');
}

export function normalizeBundleFiles(files) {
  const normalized = new Map();
  for (const [filePath, value] of getEntries(files)) {
    if (typeof filePath !== 'string' || !filePath) {
      throw new TypeError('Bundle file paths must be non-empty strings.');
    }
    normalized.set(filePath, toBundleBytes(filePath, value));
  }
  return normalized;
}

export function normalizeHostPackages(hostPackages) {
  if (hostPackages == null) {
    return [];
  }
  if (!Array.isArray(hostPackages)) {
    throw new TypeError('`hostPackages` must be an array.');
  }
  return hostPackages.map((entry) => {
    if (!entry || typeof entry !== 'object') {
      throw new TypeError('Each `hostPackages` entry must be an object.');
    }
    const type = entry.type ?? 'bundle';
    if (type === 'bundle') {
      return {
        type: 'bundle',
        files: normalizeBundleFiles(entry.files),
      };
    }
    if (type === 'directory') {
      return {
        type: 'directory',
        path: String(entry.path || '').trim(),
      };
    }
    throw new TypeError(`Unsupported host package mount type \`${type}\`.`);
  });
}

export function normalizeHostFontsDir(hostFontsDir) {
  if (hostFontsDir == null) {
    return null;
  }
  if (typeof hostFontsDir !== 'string') {
    throw new TypeError('`hostFontsDir` must be a string.');
  }
  const normalized = hostFontsDir.trim();
  return normalized ? normalized : null;
}

export function serializeQuery(query) {
  if (query == null) {
    return null;
  }
  if (typeof query === 'string') {
    return query;
  }
  return JSON.stringify(query);
}

function normalizeHostTarget(target) {
  if (target === '_current' || target === '_blank' || target === '_widget') {
    return target;
  }
  throw new TypeError('`target` must be one of `_current`, `_blank`, or `_widget`.');
}

function normalizeViewContextUpdate(update) {
  if (update == null || typeof update !== 'object' || Array.isArray(update)) {
    throw new TypeError('`update` must be an object.');
  }
  const normalized = {};
  if (Object.prototype.hasOwnProperty.call(update, 'focus')) {
    if (update.focus !== 'focus' && update.focus !== 'blur') {
      throw new TypeError('`update.focus` must be either `focus` or `blur`.');
    }
    normalized.focus = update.focus;
  }
  if (Object.prototype.hasOwnProperty.call(update, 'target')) {
    normalized.target = normalizeHostTarget(update.target);
  }
  for (const key of ['inputEnabled']) {
    if (Object.prototype.hasOwnProperty.call(update, key)) {
      if (typeof update[key] !== 'boolean') {
        throw new TypeError(`\`update.${key}\` must be a boolean.`);
      }
      normalized[key] = update[key];
    }
  }
  return normalized;
}

function normalizeOpenHostOptions(hostOptions) {
  if (hostOptions == null) {
    return null;
  }
  if (typeof hostOptions !== 'object' || Array.isArray(hostOptions)) {
    throw new TypeError('`hostOptions` must be an object when provided.');
  }

  const normalized = {};
  if (Object.prototype.hasOwnProperty.call(hostOptions, 'initialFocus')) {
    if (hostOptions.initialFocus !== 'focus' && hostOptions.initialFocus !== 'blur') {
      throw new TypeError('`hostOptions.initialFocus` must be either `focus` or `blur`.');
    }
    normalized.initialFocus = hostOptions.initialFocus;
  }
  if (Object.prototype.hasOwnProperty.call(hostOptions, 'openBlurTimeoutMs')) {
    if (hostOptions.openBlurTimeoutMs == null) {
      normalized.openBlurTimeoutMs = null;
    } else {
      const openBlurTimeoutMs = Number(hostOptions.openBlurTimeoutMs);
      if (
        !Number.isFinite(openBlurTimeoutMs) ||
        openBlurTimeoutMs < 0 ||
        !Number.isInteger(openBlurTimeoutMs)
      ) {
        throw new TypeError(
          '`hostOptions.openBlurTimeoutMs` must be a non-negative integer or null.',
        );
      }
      normalized.openBlurTimeoutMs = openBlurTimeoutMs;
    }
  }
  if (Object.prototype.hasOwnProperty.call(hostOptions, 'initialTarget')) {
    if (hostOptions.initialTarget == null) {
      normalized.initialTarget = null;
    } else {
      normalized.initialTarget = normalizeHostTarget(hostOptions.initialTarget);
    }
  }
  return normalized;
}

export function createProxyUrlResolver({ proxyUrl, targetSearchParam = 'url' }) {
  if (typeof proxyUrl !== 'string' || !proxyUrl.trim()) {
    throw new Error('`proxyUrl` must be a non-empty string.');
  }
  if (typeof targetSearchParam !== 'string' || !targetSearchParam.trim()) {
    throw new Error('`targetSearchParam` must be a non-empty string.');
  }

  const normalizedProxyUrl = proxyUrl.trim();
  const normalizedTargetSearchParam = targetSearchParam.trim();
  return (request) => {
    const target = new URL(normalizedProxyUrl, globalThis.location?.href || 'http://localhost');
    target.searchParams.set(normalizedTargetSearchParam, request.url);
    return {
      action: 'rewrite',
      url: target.toString(),
      method: request.method,
      headers: request.headers,
      body: request.body,
    };
  };
}

export function setInkRequestInterceptor(interceptor) {
  setInkRequestInterceptorBridge(interceptor);
}

export function clearInkRequestInterceptor() {
  clearInkRequestInterceptorBridge();
}

export function configureNetwork(options = {}) {
  if (options.interceptor) {
    setInkRequestInterceptor(options.interceptor);
    return;
  }
  if (options.proxyUrl) {
    setInkRequestInterceptor(createProxyUrlResolver(options));
    return;
  }
  if (options.clear) {
    clearInkRequestInterceptor();
  }
}

async function buildHttpError(response, bodyReader = (res) => res.text()) {
  let details = response.statusText;
  try {
    details = await bodyReader(response);
  } catch {
    // Keep the default status text when the body cannot be read.
  }
  const message = `Request failed with ${response.status} ${response.statusText}: ${String(details).slice(0, 200)}`;
  return new Error(message);
}

export function createVfsUrls({ baseUrl, appId }) {
  if (typeof appId !== 'string' || !appId.trim()) {
    throw new Error('`appId` must be a non-empty string.');
  }

  const normalizedBaseUrl = normalizeBaseUrl(baseUrl);
  const encodedAppId = encodeURIComponent(appId.trim());

  return {
    manifestUrl: `${normalizedBaseUrl}/apps/${encodedAppId}/manifest`,
    fileUrl(filePath) {
      if (typeof filePath !== 'string' || !filePath) {
        throw new Error('`filePath` must be a non-empty string.');
      }
      const segments = filePath
        .split('/')
        .filter(Boolean)
        .map((segment) => encodeURIComponent(segment));
      return `${normalizedBaseUrl}/apps/${encodedAppId}/files/${segments.join('/')}`;
    },
  };
}

export async function loadBundleFromVfs({
  appId,
  baseUrl,
  fetch: fetchImpl,
  signal,
  headers,
  requestInterceptor,
}) {
  const resolvedFetch = ensureFetch(fetchImpl);
  const wrappedFetch = async (url, init) =>
    fetchWithInkRequestInterceptor(url, init, {
      fetch: resolvedFetch,
      interceptor: requestInterceptor || null,
      metadata: {
        kind: 'vfs',
        appId,
      },
    });
  const { manifestUrl, fileUrl } = createVfsUrls({ baseUrl, appId });

  const manifestResponse = await wrappedFetch(manifestUrl, {
    method: 'GET',
    headers,
    signal,
  });
  if (!manifestResponse.ok) {
    throw await buildHttpError(manifestResponse);
  }

  const manifest = await manifestResponse.json();
  if (!manifest || !Array.isArray(manifest.files)) {
    throw new Error('VFS manifest must include a `files` array.');
  }

  const files = new Map();
  await Promise.all(
    manifest.files.map(async (entry) => {
      if (!entry || typeof entry.path !== 'string' || !entry.path) {
        throw new Error('Each VFS manifest entry must include a non-empty `path`.');
      }

      const response = await wrappedFetch(fileUrl(entry.path), {
        method: 'GET',
        headers,
        signal,
      });
      if (!response.ok) {
        throw await buildHttpError(response);
      }

      files.set(entry.path, new Uint8Array(await response.arrayBuffer()));
    }),
  );

  return {
    appId: manifest.appId || appId,
    manifest,
    files,
  };
}

function normalizeKeyboardCode(event) {
  return event.code || event.key || 'Unidentified';
}

function getPointerPosition(canvas, event) {
  const rect = canvas.getBoundingClientRect();
  const scaleX = rect.width > 0 ? canvas.width / rect.width : 1;
  const scaleY = rect.height > 0 ? canvas.height / rect.height : 1;
  return {
    x: (event.clientX - rect.left) * scaleX,
    y: (event.clientY - rect.top) * scaleY,
  };
}

function ensureAnimationFrameApi() {
  if (typeof globalThis.requestAnimationFrame !== 'function') {
    return {
      request(callback) {
        return setTimeout(() => callback(Date.now()), 16);
      },
      cancel(handle) {
        clearTimeout(handle);
      },
    };
  }

  return {
    request(callback) {
      return globalThis.requestAnimationFrame(callback);
    },
    cancel(handle) {
      globalThis.cancelAnimationFrame(handle);
    },
  };
}

function createDomCanvas(width, height) {
  const documentRef = globalThis.document;
  if (!documentRef || typeof documentRef.createElement !== 'function') {
    throw new Error(
      'OffscreenCanvas surfaces currently require a browser document to create a backing HTML canvas.',
    );
  }

  const canvas = documentRef.createElement('canvas');
  canvas.width = Math.max(1, Number(width) || 1);
  canvas.height = Math.max(1, Number(height) || 1);
  return canvas;
}

function normalizeHostMessageMetadata(origin, lastEventId) {
  if (typeof origin !== 'string') {
    throw new TypeError('`origin` must be a string.');
  }
  if (typeof lastEventId !== 'string') {
    throw new TypeError('`lastEventId` must be a string.');
  }
  return { origin, lastEventId };
}

function normalizeConnectivityStatus(status) {
  if (typeof status !== 'string') {
    throw new TypeError('`status` must be a string.');
  }
  const normalized = status.trim().toLowerCase();
  if (normalized !== 'online' && normalized !== 'offline') {
    throw new TypeError('`status` must be either `online` or `offline`.');
  }
  return normalized;
}

function normalizeHostMessageFormat(format) {
  if (format == null) {
    return 'auto';
  }

  if (typeof format !== 'string') {
    throw new TypeError('`format` must be a string when provided.');
  }

  const normalized = format.trim().toLowerCase();
  if (normalized === '' || normalized === 'auto') {
    return 'auto';
  }
  if (normalized === 'json') {
    return 'json';
  }
  if (normalized === 'jsonl') {
    return 'jsonl';
  }

  throw new TypeError('`format` must be one of `auto`, `json`, or `jsonl`.');
}

function serializeHostMessagePayload(dataOrJson, format) {
  if (typeof dataOrJson === 'string') {
    return {
      payloadText: dataOrJson,
      format: normalizeHostMessageFormat(format),
    };
  }

  let payloadJson;
  try {
    payloadJson = JSON.stringify(dataOrJson);
  } catch {
    throw new TypeError('dispatchMessageEvent(data) requires a JSON-serializable value.');
  }
  if (typeof payloadJson !== 'string') {
    throw new TypeError('dispatchMessageEvent(data) requires a JSON-serializable value.');
  }
  return {
    payloadText: payloadJson,
    format: 'json',
  };
}

function cloneSurfaceDescriptor(surface) {
  if (!surface) {
    return null;
  }
  return { ...surface };
}

function normalizeSurfaceDescriptor(surface) {
  if (!surface) {
    return null;
  }

  if (typeof surface !== 'object') {
    throw new TypeError('`surface` must be an object.');
  }

  if (surface.type === 'html-canvas') {
    if (!surface.canvas || typeof surface.canvas.getBoundingClientRect !== 'function') {
      throw new TypeError('`surface.canvas` must be an HTMLCanvasElement-like object.');
    }
    return {
      type: 'html-canvas',
      canvas: surface.canvas,
    };
  }

  if (surface.type === 'offscreen-canvas') {
    if (!surface.canvas || typeof surface.canvas.getContext !== 'function') {
      throw new TypeError('`surface.canvas` must be an OffscreenCanvas-like object.');
    }
    return {
      type: 'offscreen-canvas',
      canvas: surface.canvas,
    };
  }

  throw new TypeError(`Unsupported surface type: ${String(surface.type)}`);
}

function normalizeLayoutMode(value) {
  if (value == null || value === '') {
    return 'bounded';
  }
  if (value === 'bounded' || value === 'width-constrained-auto-height') {
    return value;
  }
  throw new TypeError('`layoutMode` must be either `bounded` or `width-constrained-auto-height`.');
}

export function normalizeLoopbackRoutingPolicy(value) {
  if (value == null || value === '') {
    return 'default-transport';
  }
  if (value === 'default-transport' || value === 'native') {
    return value;
  }
  throw new TypeError('`loopbackRoutingPolicy` must be `default-transport` or `native`.');
}

function normalizeThemeName(value) {
  if (value == null) {
    return null;
  }
  const themeName = String(value).trim();
  return themeName ? themeName : null;
}

function normalizeThemeCss(value) {
  if (value == null) {
    return null;
  }
  const themeCss = String(value).trim();
  return themeCss ? themeCss : null;
}

function normalizeDisplayColor(value) {
  if (value != null && (typeof value !== 'object' || Array.isArray(value))) {
    throw new TypeError('Invalid display color mode or depth.');
  }
  const mode = value?.mode ?? 'unknown';
  const bits = value?.bits ?? 0;
  if (
    !Number.isInteger(bits) ||
    bits < 0 ||
    bits > 255 ||
    !(
      (mode === 'unknown' && bits === 0) ||
      ((mode === 'color' || mode === 'monochrome') && bits > 0)
    )
  ) {
    throw new TypeError('Invalid display color mode or depth.');
  }
  return { mode, bits };
}

function isResizeOptions(value) {
  return value != null && typeof value === 'object' && !Array.isArray(value);
}

function normalizeStringMap(value, optionName) {
  if (value == null) {
    return {};
  }
  if (typeof value !== 'object' || Array.isArray(value)) {
    throw new TypeError(`\`${optionName}\` must be a plain object when provided.`);
  }
  return Object.fromEntries(
    Object.entries(value).map(([key, entryValue]) => [String(key), String(entryValue)]),
  );
}

function normalizeHostLanguageModelConfig(config) {
  if (config == null || typeof config !== 'object' || Array.isArray(config)) {
    throw new TypeError('`languageModel.getConfig()` must resolve to a config object.');
  }

  const endpoint = String(config.endpoint || '').trim();
  const apiStyle = String(config.apiStyle || '').trim();
  if (!endpoint) {
    throw new TypeError('`languageModel.getConfig()` must provide a non-empty `endpoint`.');
  }
  if (!apiStyle) {
    throw new TypeError('`languageModel.getConfig()` must provide a non-empty `apiStyle`.');
  }

  return {
    endpoint,
    defaultModel: config.defaultModel == null ? null : String(config.defaultModel).trim() || null,
    apiStyle,
    headers: normalizeStringMap(config.headers, 'languageModel.headers'),
    shareVendorHeaders: Boolean(config.shareVendorHeaders),
    vendorHeadersService:
      config.vendorHeadersService == null
        ? null
        : String(config.vendorHeadersService).trim() || null,
  };
}

function ensureHostCapabilitiesObject(value) {
  if (value == null) {
    return null;
  }
  if (typeof value !== 'object' || Array.isArray(value)) {
    throw new TypeError('`hostCapabilities` must be an object or null.');
  }
  return value;
}

function parseHostCapabilityRequest(requestJson, capability, method) {
  if (typeof requestJson !== 'string') {
    throw new TypeError(`Host capability ${capability}.${method} requires a JSON request string.`);
  }
  try {
    return JSON.parse(requestJson);
  } catch {
    throw new Error(`Host capability ${capability}.${method} received invalid request JSON.`);
  }
}

function serializeIpcResponseData(responseData) {
  const json = JSON.stringify(responseData);
  if (typeof json !== 'string') {
    throw new TypeError('Host capability handler must return JSON-serializable response data.');
  }
  return json;
}

function createSuccessResponseData() {
  return { type: 'Success' };
}

function serializeSuccessResponse() {
  return serializeIpcResponseData(createSuccessResponseData());
}

function serializePaymentCanMakePaymentResponse(result) {
  return serializeIpcResponseData({
    type: 'Payment',
    data: {
      type: 'CanMakePayment',
      data: Boolean(result),
    },
  });
}

function normalizePaymentShowResponse(result, request) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError('`payment.show()` must resolve to a PaymentResponse-like object.');
  }

  const fallbackRequestId = request?.requestId;
  const requestId = String(result.requestId ?? fallbackRequestId ?? '').trim();
  if (!requestId) {
    throw new TypeError('`payment.show()` must provide a non-empty `requestId`.');
  }

  const methodName = String(result.methodName ?? '').trim();
  if (!methodName) {
    throw new TypeError('`payment.show()` must provide a non-empty `methodName`.');
  }

  return {
    requestId,
    methodName,
    payerName: result.payerName ?? undefined,
    payerEmail: result.payerEmail ?? undefined,
    payerPhone: result.payerPhone ?? undefined,
    shippingOption: result.shippingOption ?? undefined,
    shippingAddress: result.shippingAddress ?? undefined,
    details: result.details ?? null,
  };
}

function serializePaymentShowResponse(result, request) {
  return serializeIpcResponseData({
    type: 'Payment',
    data: {
      type: 'Show',
      data: normalizePaymentShowResponse(result, request),
    },
  });
}

function normalizeGeolocationCoordinates(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(
      '`geolocation.getCurrentPosition()` must resolve to an object with `coords` and `timestamp`.',
    );
  }
  const coords = result.coords;
  if (coords == null || typeof coords !== 'object' || Array.isArray(coords)) {
    throw new TypeError(
      '`geolocation.getCurrentPosition()` must resolve to an object with a `coords` object.',
    );
  }
  return {
    latitude: normalizeFiniteNumber(coords.latitude, 0),
    longitude: normalizeFiniteNumber(coords.longitude, 0),
    accuracy: normalizeFiniteNumber(coords.accuracy, 0),
    altitude: normalizeOptionalFiniteNumber(coords.altitude),
    altitudeAccuracy: normalizeOptionalFiniteNumber(coords.altitudeAccuracy),
    heading: normalizeOptionalFiniteNumber(coords.heading),
    speed: normalizeOptionalFiniteNumber(coords.speed),
    timestamp: normalizeFiniteNumber(result.timestamp, 0),
  };
}

function serializeGeolocationPositionResponse(result) {
  const normalized = normalizeGeolocationCoordinates(result);
  return serializeIpcResponseData({
    type: 'Geolocation',
    data: {
      type: 'Position',
      data: {
        coords: {
          latitude: normalized.latitude,
          longitude: normalized.longitude,
          accuracy: normalized.accuracy,
          altitude: normalized.altitude,
          altitudeAccuracy: normalized.altitudeAccuracy,
          heading: normalized.heading,
          speed: normalized.speed,
        },
        timestamp: normalized.timestamp,
      },
    },
  });
}

function serializeGeocodeAddressResponse(result) {
  let address = null;
  if (result !== null) {
    if (result == null || typeof result !== 'object' || Array.isArray(result)) {
      throw new TypeError('geolocation.reverseGeocode() must return an address object or null.');
    }
    address = {};
    for (const name of [
      'formattedAddress',
      'country',
      'countryCode',
      'region',
      'city',
      'district',
      'street',
      'streetNumber',
      'postalCode',
    ]) {
      const value = result[name];
      if (value != null && typeof value !== 'string') {
        throw new TypeError(`Address field ${name} must be a string or null.`);
      }
      address[name] = value ?? null;
    }
  }
  return serializeIpcResponseData({
    type: 'Geolocation',
    data: { type: 'Address', data: address },
  });
}

function normalizeBatteryStatus(result, methodName = 'battery.start()') {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(`\`${methodName}\` must resolve to a battery status object.`);
  }
  return {
    charging: Boolean(result.charging),
    chargingTime: normalizeOptionalFiniteNumber(result.chargingTime),
    dischargingTime: normalizeOptionalFiniteNumber(result.dischargingTime),
    level: Math.max(0, Math.min(1, normalizeFiniteNumber(result.level, 1))),
  };
}

function serializeBatteryStatusResponse(result) {
  const normalized = normalizeBatteryStatus(result);
  return serializeIpcResponseData({
    type: 'Battery',
    data: {
      type: 'Status',
      data: {
        charging: normalized.charging,
        chargingTime: normalized.chargingTime,
        dischargingTime: normalized.dischargingTime,
        level: normalized.level,
      },
    },
  });
}

function serializeDeviceTokenResponse(result) {
  if (!result || typeof result !== 'object') {
    throw new TypeError('`device.requestToken()` must resolve to a device token object.');
  }
  const token = typeof result.token === 'string' ? result.token.trim() : '';
  const tokenType = typeof result.tokenType === 'string' ? result.tokenType.trim() : '';
  if (!token || !tokenType) {
    throw new TypeError(
      '`device.requestToken()` must return non-empty token and tokenType strings.',
    );
  }
  const expiresAt = result.expiresAt == null ? undefined : Number(result.expiresAt);
  if (expiresAt !== undefined && (!Number.isSafeInteger(expiresAt) || expiresAt < 0)) {
    throw new TypeError('`device.requestToken()` expiresAt must be a non-negative integer.');
  }
  return serializeIpcResponseData({
    type: 'Device',
    data: {
      type: 'Token',
      data: {
        token,
        tokenType,
        ...(expiresAt === undefined ? {} : { expiresAt }),
      },
    },
  });
}

function serializeOpenServiceManifestResponse(result) {
  return serializeIpcResponseData({
    type: 'OpenService',
    data: {
      type: 'Manifest',
      data: result,
    },
  });
}

function serializeOpenServiceVendorHeadersResponse(result) {
  return serializeIpcResponseData({
    type: 'OpenService',
    data: {
      type: 'VendorHeaders',
      data: normalizeStringMap(result, 'openService.getVendorHeaders() result'),
    },
  });
}

function normalizePhotoResult(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(
      '`media.takePhoto()` must resolve to an object with `data` and `mimeType`.',
    );
  }
  const mimeType = String(result.mimeType || '').trim();
  if (!mimeType) {
    throw new TypeError('`media.takePhoto()` must provide a non-empty `mimeType`.');
  }
  const data = cloneUint8Array(result.data ?? result.bytes ?? result.buffer);
  if (!data) {
    throw new TypeError(
      '`media.takePhoto()` must provide binary `data` as Uint8Array, ArrayBuffer, or TypedArray.',
    );
  }
  return { data, mimeType };
}

function normalizeMediaDeviceInfo(device, index) {
  if (device == null || typeof device !== 'object' || Array.isArray(device)) {
    throw new TypeError(
      `\`media.enumerateDevices()\` must return an array of media device objects. Invalid entry at index ${index}.`,
    );
  }

  const deviceId = String(device.deviceId || '').trim();
  if (!deviceId) {
    throw new TypeError(
      `\`media.enumerateDevices()\` entry ${index} must provide a non-empty \`deviceId\`.`,
    );
  }

  const kind = String(device.kind || '').trim();
  if (kind !== 'audioinput' && kind !== 'videoinput') {
    throw new TypeError(
      `\`media.enumerateDevices()\` entry ${index} must provide kind \`audioinput\` or \`videoinput\`.`,
    );
  }

  return {
    deviceId,
    kind,
    label: String(device.label || ''),
    groupId: device.groupId == null ? '' : String(device.groupId),
  };
}

function serializeEnumerateDevicesResponse(result) {
  if (!Array.isArray(result)) {
    throw new TypeError('`media.enumerateDevices()` must resolve to an array.');
  }

  return serializeIpcResponseData({
    type: 'Media',
    data: {
      type: 'EnumerateDevicesResult',
      data: result.map((device, index) => normalizeMediaDeviceInfo(device, index)),
    },
  });
}

function normalizeMediaTrackSettings(settings, methodName) {
  if (settings == null || typeof settings !== 'object' || Array.isArray(settings)) {
    throw new TypeError(`\`${methodName}\` must provide a \`settings\` object for each track.`);
  }

  const normalized = {};
  const deviceId = settings.deviceId == null ? null : String(settings.deviceId).trim();
  const facingMode =
    settings.facingMode == null ? null : String(settings.facingMode).trim() || null;
  const sampleRate = normalizeOptionalPositiveInteger(settings.sampleRate);
  const channelCount = normalizeOptionalPositiveInteger(settings.channelCount);
  const width = normalizeOptionalPositiveInteger(settings.width);
  const height = normalizeOptionalPositiveInteger(settings.height);
  const frameRate = normalizeOptionalPositiveNumber(settings.frameRate);

  if (deviceId) {
    normalized.deviceId = deviceId;
  }
  if (sampleRate != null) {
    normalized.sampleRate = sampleRate;
  }
  if (channelCount != null) {
    normalized.channelCount = channelCount;
  }
  if (settings.echoCancellation != null) {
    normalized.echoCancellation = Boolean(settings.echoCancellation);
  }
  if (facingMode) {
    normalized.facingMode = facingMode;
  }
  if (width != null) {
    normalized.width = width;
  }
  if (height != null) {
    normalized.height = height;
  }
  if (frameRate != null) {
    normalized.frameRate = frameRate;
  }

  return normalized;
}

function normalizeMediaTrackDescriptor(track, index, methodName) {
  if (track == null || typeof track !== 'object' || Array.isArray(track)) {
    throw new TypeError(
      `\`${methodName}\` must provide track objects. Invalid entry at index ${index}.`,
    );
  }

  const trackId = String(track.trackId || '').trim();
  if (!trackId) {
    throw new TypeError(`\`${methodName}\` track ${index} must provide a non-empty \`trackId\`.`);
  }

  const kind = String(track.kind || '').trim();
  if (kind !== 'audio' && kind !== 'video') {
    throw new TypeError(
      `\`${methodName}\` track ${index} must provide kind \`audio\` or \`video\`.`,
    );
  }

  return {
    trackId,
    kind,
    label: String(track.label || ''),
    enabled: Boolean(track.enabled),
    muted: Boolean(track.muted),
    settings: normalizeMediaTrackSettings(track.settings, methodName),
  };
}

function normalizeMediaStreamDescriptor(result, methodName = 'media.getUserMedia()') {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(`\`${methodName}\` must resolve to a media stream descriptor object.`);
  }

  const streamId = String(result.streamId || '').trim();
  if (!streamId) {
    throw new TypeError(`\`${methodName}\` must provide a non-empty \`streamId\`.`);
  }
  if (!Array.isArray(result.tracks)) {
    throw new TypeError(`\`${methodName}\` must provide a \`tracks\` array.`);
  }

  return {
    streamId,
    tracks: result.tracks.map((track, index) =>
      normalizeMediaTrackDescriptor(track, index, methodName),
    ),
  };
}

function serializeGetUserMediaResponse(result) {
  return serializeIpcResponseData({
    type: 'Media',
    data: {
      type: 'GetUserMediaResult',
      data: normalizeMediaStreamDescriptor(result),
    },
  });
}

function normalizeMediaRecorderDescriptor(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(
      '`media.createMediaRecorder()` must resolve to a media recorder descriptor object.',
    );
  }

  const recorderId = String(result.recorderId || '').trim();
  if (!recorderId) {
    throw new TypeError('`media.createMediaRecorder()` must provide a non-empty `recorderId`.');
  }

  const mimeType = String(result.mimeType || '').trim();
  if (!mimeType) {
    throw new TypeError('`media.createMediaRecorder()` must provide a non-empty `mimeType`.');
  }

  const vad = result.vad;
  const vadSupported =
    vad?.supported === true &&
    Number.isInteger(vad.minSilenceDurationMs) &&
    Number.isInteger(vad.maxSilenceDurationMs) &&
    vad.minSilenceDurationMs >= 0 &&
    vad.maxSilenceDurationMs >= vad.minSilenceDurationMs &&
    vad.maxSilenceDurationMs <= 0xffffffff;
  return {
    recorderId,
    mimeType,
    ...(vadSupported
      ? {
          vad: {
            supported: true,
            minSilenceDurationMs: vad.minSilenceDurationMs,
            maxSilenceDurationMs: vad.maxSilenceDurationMs,
          },
        }
      : {}),
  };
}

function serializeCreateMediaRecorderResponse(result) {
  return serializeIpcResponseData({
    type: 'Media',
    data: {
      type: 'CreateMediaRecorderResult',
      data: normalizeMediaRecorderDescriptor(result),
    },
  });
}

function serializeTakePhotoResponse(result) {
  const photo = normalizePhotoResult(result);
  return serializeIpcResponseData({
    type: 'Media',
    data: {
      type: 'TakePhotoResult',
      data: [Array.from(photo.data), photo.mimeType],
    },
  });
}

function serializeLanguageModelConfigResponse(result) {
  return serializeIpcResponseData({
    type: 'LanguageModel',
    data: {
      type: 'Config',
      data: normalizeHostLanguageModelConfig(result),
    },
  });
}

function normalizeSpeechAudioFormat(format) {
  return ['pcm', 'mp3', 'ogg_opus'].includes(format) ? format : 'ogg_opus';
}

function serializeSpeechSynthesisStartedResponse(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError('`speech.synthesize()` must resolve to synthesis task metadata.');
  }
  const synthesisId = String(result.synthesisId || '').trim();
  const mimeType = String(result.mimeType || '').trim();
  const audioConfig = result.audioConfig;
  if (!synthesisId || !mimeType || audioConfig == null || typeof audioConfig !== 'object') {
    throw new TypeError(
      '`speech.synthesize()` must provide `synthesisId`, `mimeType`, and `audioConfig`.',
    );
  }
  return serializeIpcResponseData({
    type: 'Speech',
    data: {
      type: 'SynthesisStarted',
      data: {
        synthesisId,
        mimeType,
        audioConfig: {
          format: normalizeSpeechAudioFormat(audioConfig.format),
          sampleRate: Math.max(1, Math.trunc(Number(audioConfig.sampleRate) || 0)),
          channels: Math.max(1, Math.min(2, Math.trunc(Number(audioConfig.channels) || 0))),
          sampleFormat: audioConfig.sampleFormat === 's16' ? 's16' : null,
        },
        language: String(result.language || ''),
        subtitleGranularity:
          result.subtitleGranularity === 'word' || result.subtitleGranularity === 'none'
            ? result.subtitleGranularity
            : 'sentence',
      },
    },
  });
}

function serializeSpeechRecognitionCapabilitiesResponse(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError('`speech.getRecognitionCapabilities()` must return an object.');
  }
  const audioFormats = Array.isArray(result.audioFormats)
    ? result.audioFormats.map((format) => ({
        mimeType: String(format?.mimeType || ''),
        sampleRates: Array.isArray(format?.sampleRates) ? format.sampleRates.map(Number) : [],
        channelCounts: Array.isArray(format?.channelCounts) ? format.channelCounts.map(Number) : [],
        sampleFormats: Array.isArray(format?.sampleFormats)
          ? format.sampleFormats.filter((value) => value === 's16' || value === 'f32')
          : [],
      }))
    : [];
  return serializeIpcResponseData({
    type: 'Speech',
    data: {
      type: 'RecognitionCapabilities',
      data: {
        audioFormats,
        maxChunkBytes: Math.max(1, Math.trunc(Number(result.maxChunkBytes) || 0)),
        interimResults: Boolean(result.interimResults),
        maxAlternatives: Math.max(1, Math.trunc(Number(result.maxAlternatives) || 1)),
        phrases: Boolean(result.phrases),
        contextUpdates: Boolean(result.contextUpdates),
        segmentationModes: Array.isArray(result.segmentationModes)
          ? result.segmentationModes.filter((value) => ['auto', 'vad', 'semantic'].includes(value))
          : [],
        vadSilenceDuration: {
          supported: Boolean(result.vadSilenceDuration?.supported),
          minMs: Number.isInteger(result.vadSilenceDuration?.minMs)
            ? result.vadSilenceDuration.minMs
            : null,
          maxMs: Number.isInteger(result.vadSilenceDuration?.maxMs)
            ? result.vadSilenceDuration.maxMs
            : null,
        },
      },
    },
  });
}

function normalizeMediaLibraryAsset(result, method) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError(`\`mediaLibrary.${method}()\` must return an asset object.`);
  }
  const id = String(result.id || '').trim();
  if (!id) {
    throw new TypeError(`\`mediaLibrary.${method}()\` must return a non-empty asset \`id\`.`);
  }
  const mediaType = String(result.mediaType || '');
  if (mediaType !== 'image' && mediaType !== 'audio') {
    throw new TypeError(
      `\`mediaLibrary.${method}()\` must return \`mediaType\` as \`image\` or \`audio\`.`,
    );
  }
  return {
    id,
    mediaType,
    mimeType: result.mimeType == null ? null : String(result.mimeType),
    width: result.width == null ? null : Math.max(0, Math.trunc(Number(result.width) || 0)),
    height: result.height == null ? null : Math.max(0, Math.trunc(Number(result.height) || 0)),
    durationMs:
      result.durationMs == null ? null : Math.max(0, Math.trunc(Number(result.durationMs) || 0)),
    creationTime: result.creationTime == null ? null : Math.trunc(Number(result.creationTime)),
    modificationTime:
      result.modificationTime == null ? null : Math.trunc(Number(result.modificationTime)),
    filename: result.filename == null ? null : String(result.filename),
    size: result.size == null ? null : Math.max(0, Math.trunc(Number(result.size) || 0)),
  };
}

function serializeMediaLibraryAuthorizationStatus(result) {
  const status = String(result);
  if (!['prompt', 'restricted', 'denied', 'limited', 'granted'].includes(status)) {
    throw new TypeError('Media-library authorization status is invalid.');
  }
  return serializeIpcResponseData({
    type: 'MediaLibrary',
    data: { type: 'AuthorizationStatus', data: status },
  });
}

function serializeMediaLibraryListResponse(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError('`mediaLibrary.list()` must return a page object.');
  }
  const access = String(result.access);
  if (access !== 'limited' && access !== 'full') {
    throw new TypeError('`mediaLibrary.list()` must return `access` as `limited` or `full`.');
  }
  return serializeIpcResponseData({
    type: 'MediaLibrary',
    data: {
      type: 'ListResult',
      data: {
        items: Array.isArray(result.items)
          ? result.items.map((asset) => normalizeMediaLibraryAsset(asset, 'list'))
          : [],
        nextCursor: result.nextCursor == null ? null : String(result.nextCursor),
        access,
      },
    },
  });
}

function serializeMediaLibraryGetResponse(result) {
  if (result == null || typeof result !== 'object' || Array.isArray(result)) {
    throw new TypeError('`mediaLibrary.get()` must return a resource object.');
  }
  const data = cloneUint8Array(result.data);
  if (!data) {
    throw new TypeError(
      '`mediaLibrary.get()` must return binary `data` as Uint8Array, ArrayBuffer, or TypedArray.',
    );
  }
  const mimeType = String(result.mimeType || '').trim();
  const filename = String(result.filename || '').trim();
  if (!mimeType || !filename) {
    throw new TypeError('`mediaLibrary.get()` must return non-empty `mimeType` and `filename`.');
  }
  return serializeIpcResponseData({
    type: 'MediaLibrary',
    data: {
      type: 'GetResult',
      data: {
        asset: normalizeMediaLibraryAsset(result.asset, 'get'),
        data: Array.from(data),
        mimeType,
        filename,
      },
    },
  });
}

function serializeMediaLibrarySaveResponse(result) {
  return serializeIpcResponseData({
    type: 'MediaLibrary',
    data: { type: 'SaveResult', data: normalizeMediaLibraryAsset(result, 'save') },
  });
}

const HOST_CAPABILITY_SERIALIZERS = {
  permissions: {
    request: (result) => {
      if (
        !Array.isArray(result) ||
        result.some(
          (item) =>
            !item ||
            !['geolocation', 'camera', 'microphone'].includes(item.name) ||
            typeof item.granted !== 'boolean',
        )
      ) {
        throw new TypeError('permissions.request() must return permission decisions.');
      }
      return JSON.stringify({ type: 'Permissions', data: result });
    },
  },
  speech: {
    cancelSpeak: () => serializeSuccessResponse(),
    speak: () => serializeSuccessResponse(),
    synthesize: (result) => serializeSpeechSynthesisStartedResponse(result),
    abortSynthesis: () => serializeSuccessResponse(),
    startRecognition: () => serializeSuccessResponse(),
    stopRecognition: () => serializeSuccessResponse(),
    abortRecognition: () => serializeSuccessResponse(),
    getRecognitionCapabilities: (result) => serializeSpeechRecognitionCapabilitiesResponse(result),
    openRecognitionStream: () => serializeSuccessResponse(),
    writeRecognitionAudio: () => serializeSuccessResponse(),
    finishRecognitionStream: () => serializeSuccessResponse(),
    abortRecognitionStream: () => serializeSuccessResponse(),
    updateRecognitionContext: () => serializeSuccessResponse(),
  },
  geolocation: {
    reverseGeocode: (result) => serializeGeocodeAddressResponse(result),
    getCurrentPosition: (result) => serializeGeolocationPositionResponse(result),
    watchPosition: () => serializeSuccessResponse(),
    clearWatch: () => serializeSuccessResponse(),
  },
  battery: {
    start: (result) => serializeBatteryStatusResponse(result),
    stop: () => serializeSuccessResponse(),
  },
  device: {
    requestToken: (result) => serializeDeviceTokenResponse(result),
  },
  payment: {
    canMakePayment: (result) => serializePaymentCanMakePaymentResponse(result),
    show: (result, request) => serializePaymentShowResponse(result, request),
    abort: () => serializeSuccessResponse(),
    complete: () => serializeSuccessResponse(),
  },
  absoluteOrientation: {
    start: () => serializeSuccessResponse(),
    stop: () => serializeSuccessResponse(),
  },
  accelerometer: {
    start: () => serializeSuccessResponse(),
    stop: () => serializeSuccessResponse(),
  },
  gyroscope: {
    start: () => serializeSuccessResponse(),
    stop: () => serializeSuccessResponse(),
  },
  magnetometer: {
    start: () => serializeSuccessResponse(),
    stop: () => serializeSuccessResponse(),
  },
  media: {
    enumerateDevices: (result) => serializeEnumerateDevicesResponse(result),
    getUserMedia: (result) => serializeGetUserMediaResponse(result),
    stopMediaTrack: () => serializeSuccessResponse(),
    startAudioTrack: () => serializeSuccessResponse(),
    stopAudioTrack: () => serializeSuccessResponse(),
    createMediaRecorder: (result) => serializeCreateMediaRecorderResponse(result),
    startMediaRecorder: () => serializeSuccessResponse(),
    pauseMediaRecorder: () => serializeSuccessResponse(),
    resumeMediaRecorder: () => serializeSuccessResponse(),
    requestMediaRecorderData: () => serializeSuccessResponse(),
    stopMediaRecorder: () => serializeSuccessResponse(),
    takePhoto: (result) => serializeTakePhotoResponse(result),
  },
  mediaLibrary: {
    getAuthorizationStatus: (result) => serializeMediaLibraryAuthorizationStatus(result),
    requestAuthorization: (result) => serializeMediaLibraryAuthorizationStatus(result),
    list: (result) => serializeMediaLibraryListResponse(result),
    get: (result) => serializeMediaLibraryGetResponse(result),
    save: (result) => serializeMediaLibrarySaveResponse(result),
  },
  openService: {
    getManifest: (result) => serializeOpenServiceManifestResponse(result),
    getVendorHeaders: (result) => serializeOpenServiceVendorHeadersResponse(result),
  },
  languageModel: {
    getConfig: (result) => serializeLanguageModelConfigResponse(result),
  },
};

function getBrowserMediaDevices() {
  const mediaDevices = globalThis.navigator?.mediaDevices;
  if (!mediaDevices || typeof mediaDevices !== 'object') {
    return null;
  }
  return mediaDevices;
}

function getBrowserMediaRecorderConstructor() {
  return typeof globalThis.MediaRecorder === 'function' ? globalThis.MediaRecorder : null;
}

function dispatchHostCapabilityCustomEvent(target, eventType, detail) {
  if (!target || typeof target.dispatchEvent !== 'function' || typeof CustomEvent !== 'function') {
    return;
  }
  target.dispatchEvent(new CustomEvent(eventType, { detail }));
}

function normalizeBrowserTrackConstraints(constraints) {
  if (!constraints || typeof constraints !== 'object') {
    return true;
  }

  const normalized = {};
  if (constraints.deviceId) {
    normalized.deviceId = constraints.deviceId;
  }
  if (constraints.sampleRate != null) {
    normalized.sampleRate = constraints.sampleRate;
  }
  if (constraints.channelCount != null) {
    normalized.channelCount = constraints.channelCount;
  }
  if (constraints.echoCancellation != null) {
    normalized.echoCancellation = Boolean(constraints.echoCancellation);
  }
  if (constraints.facingMode) {
    normalized.facingMode = constraints.facingMode;
  }
  if (constraints.width != null) {
    normalized.width = constraints.width;
  }
  if (constraints.height != null) {
    normalized.height = constraints.height;
  }
  if (constraints.frameRate != null) {
    normalized.frameRate = constraints.frameRate;
  }
  return Object.keys(normalized).length > 0 ? normalized : true;
}

function normalizeBrowserMediaTrackDescriptor(track) {
  const settings = typeof track?.getSettings === 'function' ? track.getSettings() || {} : {};
  const normalizedSettings = {};
  if (settings.deviceId) {
    normalizedSettings.deviceId = String(settings.deviceId);
  }
  if (settings.sampleRate != null) {
    normalizedSettings.sampleRate = Math.max(1, Math.trunc(Number(settings.sampleRate) || 0));
  }
  if (settings.channelCount != null) {
    normalizedSettings.channelCount = Math.max(1, Math.trunc(Number(settings.channelCount) || 0));
  }
  if (settings.echoCancellation != null) {
    normalizedSettings.echoCancellation = Boolean(settings.echoCancellation);
  }
  if (settings.facingMode) {
    normalizedSettings.facingMode = String(settings.facingMode);
  }
  if (settings.width != null) {
    normalizedSettings.width = Math.max(1, Math.trunc(Number(settings.width) || 0));
  }
  if (settings.height != null) {
    normalizedSettings.height = Math.max(1, Math.trunc(Number(settings.height) || 0));
  }
  if (settings.frameRate != null) {
    normalizedSettings.frameRate = Math.max(0, Number(settings.frameRate) || 0);
  }

  return {
    trackId: String(track?.id || ''),
    kind: track?.kind === 'video' ? 'video' : 'audio',
    label: String(track?.label || ''),
    enabled: track?.enabled !== false,
    muted: Boolean(track?.muted),
    settings: normalizedSettings,
  };
}

async function blobToUint8Array(blob) {
  if (!blob || typeof blob.arrayBuffer !== 'function') {
    return new Uint8Array();
  }
  const buffer = await blob.arrayBuffer();
  return new Uint8Array(buffer);
}

const browserMediaStreamsSymbol = Symbol.for('com.rokid.jsui.ink.mediaStreams');

function getBrowserMediaStreamRegistry() {
  const current = globalThis[browserMediaStreamsSymbol];
  if (current instanceof Map) {
    return current;
  }
  const registry = new Map();
  globalThis[browserMediaStreamsSymbol] = registry;
  return registry;
}

function oggCrc(bytes) {
  let crc = 0;
  for (const byte of bytes) {
    crc ^= byte << 24;
    for (let bit = 0; bit < 8; bit += 1) {
      crc = (crc << 1) ^ (crc & 0x80000000 ? 0x04c11db7 : 0);
    }
  }
  return crc >>> 0;
}

function createOggPage(packet, serial, sequence, granule, headerType) {
  const segments = [];
  let remaining = packet.byteLength;
  while (remaining >= 255) {
    segments.push(255);
    remaining -= 255;
  }
  segments.push(remaining);
  const page = new Uint8Array(27 + segments.length + packet.byteLength);
  const view = new DataView(page.buffer);
  page.set([79, 103, 103, 83], 0);
  page[5] = headerType;
  view.setBigUint64(6, BigInt(granule), true);
  view.setUint32(14, serial, true);
  view.setUint32(18, sequence, true);
  page[26] = segments.length;
  page.set(segments, 27);
  page.set(packet, 27 + segments.length);
  view.setUint32(22, oggCrc(page), true);
  return page;
}

function createOpusHead(sampleRate, channels) {
  const packet = new Uint8Array(19);
  const view = new DataView(packet.buffer);
  packet.set(new TextEncoder().encode('OpusHead'));
  packet[8] = 1;
  packet[9] = channels;
  view.setUint16(10, 312, true);
  view.setUint32(12, sampleRate, true);
  return packet;
}

function createOpusTags() {
  const vendor = new TextEncoder().encode('Ink Web');
  const packet = new Uint8Array(16 + vendor.length);
  const view = new DataView(packet.buffer);
  packet.set(new TextEncoder().encode('OpusTags'));
  view.setUint32(8, vendor.length, true);
  packet.set(vendor, 12);
  return packet;
}

class BrowserOggOpusMuxer {
  constructor(sampleRate, channels) {
    this.serial = Math.floor(Math.random() * 0xffffffff) >>> 0;
    this.sequence = 0;
    this.pending = null;
    this.headers = [
      createOggPage(createOpusHead(sampleRate, channels), this.serial, this.sequence++, 0, 2),
      createOggPage(createOpusTags(), this.serial, this.sequence++, 0, 0),
    ];
  }

  add(packet, granule) {
    const output = this.headers.splice(0);
    if (this.pending) {
      output.push(
        createOggPage(this.pending.packet, this.serial, this.sequence++, this.pending.granule, 0),
      );
    }
    this.pending = { packet, granule };
    return output;
  }

  finish() {
    const output = this.headers.splice(0);
    if (this.pending) {
      output.push(
        createOggPage(this.pending.packet, this.serial, this.sequence++, this.pending.granule, 4),
      );
      this.pending = null;
    }
    return output;
  }
}

class BrowserPcmMediaRecorder extends EventTarget {
  constructor(stream, mimeType) {
    super();
    this.stream = stream;
    this.mimeType = mimeType;
    this.state = 'inactive';
    this.chunks = [];
    this.timesliceTimer = null;
  }

  _emitData(parts, type, isLastChunk = false) {
    const event = new Event('dataavailable');
    Object.defineProperties(event, {
      data: { value: new Blob(parts, { type }) },
      inkIsLastChunk: { value: isLastChunk },
    });
    this.dispatchEvent(event);
  }

  _emitError(error) {
    const event = new Event('error');
    Object.defineProperty(event, 'error', { value: error });
    this.dispatchEvent(event);
  }

  start(timeslice) {
    if (this.state !== 'inactive') {
      throw new DOMException('MediaRecorder is not inactive', 'InvalidStateError');
    }
    this.state = 'recording';
    this._startCapture().catch((error) => {
      this.state = 'inactive';
      this._emitError(error);
    });
    if (timeslice > 0) {
      this.timesliceTimer = setInterval(() => this.requestData(), timeslice);
    }
  }

  async _startCapture() {
    const AudioContextConstructor = globalThis.AudioContext || globalThis.webkitAudioContext;
    if (typeof AudioContextConstructor !== 'function') {
      throw new DOMException('Web Audio capture is unavailable', 'NotSupportedError');
    }
    const audioTrack = this.stream.getAudioTracks?.()[0];
    const settings = audioTrack?.getSettings?.() || {};
    const requestedSampleRate = Math.max(8000, Math.trunc(Number(settings.sampleRate) || 48000));
    this.channels = Math.min(2, Math.max(1, Math.trunc(Number(settings.channelCount) || 1)));
    this.context = new AudioContextConstructor({ sampleRate: requestedSampleRate });
    this.sampleRate = this.context.sampleRate;
    this.source = this.context.createMediaStreamSource(this.stream);
    this.processor = this.context.createScriptProcessor(4096, this.channels, this.channels);
    this.silentGain = this.context.createGain();
    this.silentGain.gain.value = 0;
    this.processor.onaudioprocess = (event) => this._processAudio(event.inputBuffer);
    this.source.connect(this.processor);
    this.processor.connect(this.silentGain);
    this.silentGain.connect(this.context.destination);
    if (this.mimeType === 'audio/ogg;codecs=opus') {
      await this._startOpusEncoder();
    }
    await this.context.resume();
    this.dispatchEvent(new Event('start'));
  }

  async _startOpusEncoder() {
    if (
      typeof globalThis.AudioEncoder !== 'function' ||
      typeof globalThis.AudioData !== 'function'
    ) {
      throw new DOMException('WebCodecs Opus encoder is unavailable', 'NotSupportedError');
    }
    const config = {
      codec: 'opus',
      sampleRate: this.sampleRate,
      numberOfChannels: this.channels,
      bitrate: 64000,
    };
    if (typeof globalThis.AudioEncoder.isConfigSupported === 'function') {
      const support = await globalThis.AudioEncoder.isConfigSupported(config);
      if (!support?.supported) {
        throw new DOMException('WebCodecs Opus configuration is unsupported', 'NotSupportedError');
      }
    }
    this.oggMuxer = new BrowserOggOpusMuxer(this.sampleRate, this.channels);
    this.encoder = new globalThis.AudioEncoder({
      output: (chunk) => {
        const packet = new Uint8Array(chunk.byteLength);
        chunk.copyTo(packet);
        const duration = Number(chunk.duration) || 0;
        const granule = 312 + Math.round(((Number(chunk.timestamp) + duration) * 48000) / 1000000);
        const pages = this.oggMuxer.add(packet, granule);
        if (pages.length > 0) {
          this._emitData(pages, this.mimeType, false);
        }
      },
      error: (error) => this._emitError(error),
    });
    this.encoder.configure(config);
    this.nextTimestamp = 0;
  }

  _processAudio(input) {
    if (this.state !== 'recording') {
      return;
    }
    const frames = input.length;
    if (this.encoder) {
      const planar = new Float32Array(frames * this.channels);
      for (let channel = 0; channel < this.channels; channel += 1) {
        planar.set(
          input.getChannelData(Math.min(channel, input.numberOfChannels - 1)),
          channel * frames,
        );
      }
      const data = new globalThis.AudioData({
        format: 'f32-planar',
        sampleRate: this.sampleRate,
        numberOfFrames: frames,
        numberOfChannels: this.channels,
        timestamp: this.nextTimestamp,
        data: planar,
      });
      this.nextTimestamp += Math.round((frames * 1000000) / this.sampleRate);
      this.encoder.encode(data);
      data.close();
      return;
    }
    const pcm = new Int16Array(frames * this.channels);
    for (let frame = 0; frame < frames; frame += 1) {
      for (let channel = 0; channel < this.channels; channel += 1) {
        const samples = input.getChannelData(Math.min(channel, input.numberOfChannels - 1));
        const sample = Math.max(-1, Math.min(1, samples[frame]));
        pcm[frame * this.channels + channel] = sample < 0 ? sample * 32768 : sample * 32767;
      }
    }
    this.chunks.push(new Uint8Array(pcm.buffer));
  }

  pause() {
    if (this.state !== 'recording')
      throw new DOMException('MediaRecorder is not recording', 'InvalidStateError');
    this.state = 'paused';
    this.dispatchEvent(new Event('pause'));
  }

  resume() {
    if (this.state !== 'paused')
      throw new DOMException('MediaRecorder is not paused', 'InvalidStateError');
    this.state = 'recording';
    this.dispatchEvent(new Event('resume'));
  }

  requestData() {
    if (this.encoder || this.chunks.length === 0) return;
    this._emitData(this.chunks.splice(0), 'audio/pcm', false);
  }

  stop() {
    if (this.state === 'inactive') return;
    this.state = 'inactive';
    clearInterval(this.timesliceTimer);
    this.timesliceTimer = null;
    this.processor?.disconnect();
    this.source?.disconnect();
    this.silentGain?.disconnect();
    this._finishCapture().catch((error) => this._emitError(error));
  }

  async _finishCapture() {
    if (this.encoder) {
      await this.encoder.flush();
      const pages = this.oggMuxer.finish();
      this._emitData(pages, this.mimeType, true);
      this.encoder.close();
    } else {
      this._emitData(this.chunks.splice(0), 'audio/pcm', true);
    }
    await this.context?.close();
    this.dispatchEvent(new Event('stop'));
  }
}

function createDefaultBrowserMediaCapability(eventTarget) {
  const mediaDevices = getBrowserMediaDevices();
  const BrowserMediaRecorder = getBrowserMediaRecorderConstructor();
  if (!mediaDevices || typeof mediaDevices.getUserMedia !== 'function') {
    return null;
  }

  const streams = getBrowserMediaStreamRegistry();
  const recorders = new Map();
  let deviceChangeBound = false;

  const dispatchDevicesChanged = async () => {
    if (typeof mediaDevices.enumerateDevices !== 'function') {
      return;
    }
    try {
      const devices = await mediaDevices.enumerateDevices();
      dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaDevicesChanged', {
        targetId: 'media-devices',
        devices: Array.isArray(devices)
          ? devices.map((device) => ({
              deviceId: String(device?.deviceId || ''),
              kind: String(device?.kind || ''),
              label: String(device?.label || ''),
              groupId: String(device?.groupId || ''),
            }))
          : [],
      });
    } catch (error) {
      console.error('InkView browser media backend failed to enumerate devices change.', error);
    }
  };

  const ensureDeviceChangeListener = () => {
    if (deviceChangeBound || typeof mediaDevices.addEventListener !== 'function') {
      return;
    }
    mediaDevices.addEventListener('devicechange', dispatchDevicesChanged);
    deviceChangeBound = true;
  };

  return {
    async enumerateDevices() {
      ensureDeviceChangeListener();
      if (typeof mediaDevices.enumerateDevices !== 'function') {
        return [];
      }
      const devices = await mediaDevices.enumerateDevices();
      return Array.isArray(devices)
        ? devices.map((device) => ({
            deviceId: String(device?.deviceId || ''),
            kind: String(device?.kind || ''),
            label: String(device?.label || ''),
            groupId: String(device?.groupId || ''),
          }))
        : [];
    },
    async getUserMedia(request) {
      ensureDeviceChangeListener();
      const browserConstraints = {
        audio: request?.constraints?.audio
          ? normalizeBrowserTrackConstraints(request.constraints.audio)
          : false,
        video: request?.constraints?.video
          ? normalizeBrowserTrackConstraints(request.constraints.video)
          : false,
      };
      const stream = await mediaDevices.getUserMedia(browserConstraints);
      streams.set(request.streamId, stream);

      const tracks = stream.getTracks().map((track) => {
        const streamId = request.streamId;
        const trackId = String(track?.id || '');
        if (typeof track?.addEventListener === 'function') {
          track.addEventListener('ended', () => {
            dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaTrackEnded', {
              targetId: trackId,
              streamId,
              trackId,
            });
          });
          track.addEventListener('mute', () => {
            dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaTrackMuted', {
              targetId: trackId,
              streamId,
              trackId,
            });
          });
          track.addEventListener('unmute', () => {
            dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaTrackUnmuted', {
              targetId: trackId,
              streamId,
              trackId,
            });
          });
        }
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaTrackStarted', {
          targetId: trackId,
          streamId,
          trackId,
        });
        return normalizeBrowserMediaTrackDescriptor(track);
      });

      return {
        streamId: request.streamId,
        tracks,
      };
    },
    stopMediaTrack(request) {
      const stream = streams.get(request?.streamId);
      if (!stream || typeof stream.getTracks !== 'function') {
        return;
      }
      const track = stream.getTracks().find((entry) => String(entry?.id || '') === request.trackId);
      if (!track) {
        return;
      }
      if (typeof track.stop === 'function') {
        track.stop();
      }
      dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaTrackEnded', {
        targetId: request.trackId,
        streamId: request.streamId,
        trackId: request.trackId,
      });
      if (stream.getTracks().every((entry) => entry.readyState === 'ended')) {
        streams.delete(request.streamId);
      }
    },
    createMediaRecorder(request) {
      const stream = streams.get(request?.streamId);
      if (!stream) {
        throw new Error(`Media stream ${String(request?.streamId || '')} is unavailable.`);
      }
      const requestedMimeType = String(request?.mimeType || '');
      const browserSupportsMimeType =
        BrowserMediaRecorder &&
        (!requestedMimeType ||
          typeof BrowserMediaRecorder.isTypeSupported !== 'function' ||
          BrowserMediaRecorder.isTypeSupported(requestedMimeType));
      const recorder = browserSupportsMimeType
        ? requestedMimeType
          ? new BrowserMediaRecorder(stream, { mimeType: requestedMimeType })
          : new BrowserMediaRecorder(stream)
        : new BrowserPcmMediaRecorder(stream, requestedMimeType);
      const session = {
        recorder,
        mimeType: String(recorder.mimeType || request.mimeType || ''),
        pendingStop: false,
        pendingData: Promise.resolve(),
      };
      recorders.set(request.recorderId, session);

      recorder.addEventListener('start', () => {
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderStarted', {
          targetId: request.recorderId,
          recorderId: request.recorderId,
        });
      });
      recorder.addEventListener('pause', () => {
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderPaused', {
          targetId: request.recorderId,
          recorderId: request.recorderId,
        });
      });
      recorder.addEventListener('resume', () => {
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderResumed', {
          targetId: request.recorderId,
          recorderId: request.recorderId,
        });
      });
      recorder.addEventListener('stop', async () => {
        await session.pendingData;
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderStopped', {
          targetId: request.recorderId,
          recorderId: request.recorderId,
          mimeType: session.mimeType,
        });
        recorders.delete(request.recorderId);
      });
      recorder.addEventListener('error', (event) => {
        const message = event?.error?.message || event?.message || 'Browser MediaRecorder failed.';
        dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderError', {
          targetId: request.recorderId,
          recorderId: request.recorderId,
          message,
        });
      });
      recorder.addEventListener('dataavailable', (event) => {
        const voiceActive = event.voiceActive;
        session.pendingData = session.pendingData.then(async () => {
          const bytes = await blobToUint8Array(event?.data);
          const isLastChunk =
            typeof event?.inkIsLastChunk === 'boolean'
              ? event.inkIsLastChunk
              : Boolean(session.pendingStop);
          if (isLastChunk) {
            session.pendingStop = false;
          }
          dispatchHostCapabilityCustomEvent(eventTarget, 'media.mediaRecorderData', {
            targetId: request.recorderId,
            recorderId: request.recorderId,
            bytes,
            mimeType: String(event?.data?.type || session.mimeType || ''),
            isLastChunk,
            ...(typeof voiceActive === 'boolean' ? { voiceActive } : {}),
          });
        });
      });

      return {
        recorderId: request.recorderId,
        mimeType: session.mimeType,
      };
    },
    startMediaRecorder(request) {
      const session = recorders.get(request?.recorderId);
      if (!session) {
        throw new Error(`MediaRecorder ${String(request?.recorderId || '')} is unavailable.`);
      }
      if (request?.timesliceMs != null) {
        session.recorder.start(request.timesliceMs);
      } else {
        session.recorder.start();
      }
    },
    pauseMediaRecorder(request) {
      const session = recorders.get(request?.recorderId);
      if (!session) {
        throw new Error(`MediaRecorder ${String(request?.recorderId || '')} is unavailable.`);
      }
      session.recorder.pause();
    },
    resumeMediaRecorder(request) {
      const session = recorders.get(request?.recorderId);
      if (!session) {
        throw new Error(`MediaRecorder ${String(request?.recorderId || '')} is unavailable.`);
      }
      session.recorder.resume();
    },
    requestMediaRecorderData(request) {
      const session = recorders.get(request?.recorderId);
      if (!session) {
        throw new Error(`MediaRecorder ${String(request?.recorderId || '')} is unavailable.`);
      }
      session.recorder.requestData();
    },
    stopMediaRecorder(request) {
      const session = recorders.get(request?.recorderId);
      if (!session) {
        return;
      }
      session.pendingStop = true;
      session.recorder.stop();
    },
  };
}

function statusBarState(result, request) {
  if (!['auto', 'visible', 'hidden'].includes(request.preferredVisibility)) {
    throw new TypeError('Invalid preferred status bar visibility.');
  }
  if (
    !result ||
    typeof result.supported !== 'boolean' ||
    typeof result.controllable !== 'boolean' ||
    (result.visible !== null && typeof result.visible !== 'boolean')
  ) {
    throw new TypeError(
      'Status bar host must report supported, controllable, and visible (boolean or null).',
    );
  }
  return {
    preferredVisibility: request.preferredVisibility,
    supported: result.supported,
    controllable: request.active && result.controllable,
    visible: result.visible,
  };
}

const MAPS_ERROR_REASONS = [
  'unsupported',
  'busy',
  'invalid-state',
  'permission-denied',
  'destination-not-found',
  'destination-ambiguous',
  'position-unavailable',
  'route-not-found',
  'service-unavailable',
  'cancelled',
  'timeout',
  'internal-error',
];
const MAPS_STATES = ['starting', 'active', 'rerouting', 'ending', 'unknown', 'ended'];
const MAPS_MODES = ['walking', 'cycling', 'driving'];
const MAPS_END_REASONS = ['requested', 'user', 'arrived', 'interrupted', 'error'];

function mapsHostError(cause, fallback = 'internal-error') {
  const reason = MAPS_ERROR_REASONS.includes(cause?.reason) ? cause.reason : fallback;
  return new Error(`MAPS_${reason}: ${cause?.message || String(cause)}`);
}

function normalizeMapsDestination(value) {
  if (
    value?.type === 'poi' &&
    value.provider === 'amap' &&
    typeof value.id === 'string' &&
    value.id.trim() &&
    !('address' in value)
  ) {
    return { type: 'poi', provider: 'amap', id: value.id.trim() };
  }
  if (
    value?.type === 'address' &&
    typeof value.address === 'string' &&
    value.address.trim() &&
    !('id' in value) &&
    !('provider' in value)
  ) {
    return { type: 'address', address: value.address.trim() };
  }
  throw mapsHostError(new Error('Invalid Maps destination'));
}

function normalizeMapsSnapshot(value, sessionId = null) {
  if (
    !value ||
    typeof value.sessionId !== 'string' ||
    !value.sessionId.trim() ||
    (sessionId && value.sessionId !== sessionId) ||
    !Number.isSafeInteger(value.version) ||
    value.version < 1 ||
    !MAPS_STATES.includes(value.state) ||
    !MAPS_MODES.includes(value.travelMode) ||
    (value.state === 'ended'
      ? !MAPS_END_REASONS.includes(value.endReason)
      : value.endReason != null) ||
    (value.endReason === 'error' && !value.error) ||
    (value.error &&
      (!MAPS_ERROR_REASONS.includes(value.error.reason) || typeof value.error.message !== 'string'))
  ) {
    throw mapsHostError(new Error('Invalid Maps session snapshot'));
  }
  return {
    sessionId: value.sessionId,
    version: value.version,
    state: value.state,
    destination: normalizeMapsDestination(value.destination),
    travelMode: value.travelMode,
    endReason: value.endReason ?? null,
    error: value.error ? { reason: value.error.reason, message: value.error.message } : null,
  };
}

function createMapsHostCapability(capability, onInterrupted) {
  const required = ['getCapabilities', 'navigate', 'reroute', 'end', 'getSession'];
  const configured = capability && required.every((key) => typeof capability[key] === 'function');
  const owners = new Map();
  let disposed = false;
  let closeTask = Promise.resolve();
  let cleanup = null;
  return {
    source: capability,
    acceptEvent(detail) {
      return (
        !disposed &&
        configured &&
        detail?.snapshot &&
        owners.get(detail.targetId) === detail.snapshot.sessionId
      );
    },
    release() {
      if (disposed) return;
      closeTask = closeTask.then(() => capability?.onCloseRequested?.()).catch(console.error);
      return closeTask;
    },
    dispose() {
      if (cleanup) return cleanup;
      disposed = true;
      const interrupted = [...owners];
      owners.clear();
      for (const [targetId, sessionId] of interrupted) onInterrupted?.(targetId, sessionId);
      cleanup = closeTask.then(() => capability?.onDestroy?.()).catch(console.error);
      return cleanup;
    },
    async invoke(method, request) {
      if (disposed) throw mapsHostError(new Error('Maps host was replaced'), 'service-unavailable');
      if (!configured) {
        if (method === 'getCapabilities')
          return {
            type: 'Maps',
            data: { type: 'Capabilities', data: { supported: false, travelModes: [] } },
          };
        throw mapsHostError(new Error('Maps capability is not configured'), 'unsupported');
      }
      if (!required.includes(method))
        throw mapsHostError(new Error('Unknown Maps method'), 'unsupported');
      if (method !== 'getCapabilities') {
        requireStringField(request.targetId, 'targetId', 'maps');
        requireStringField(request.sessionId, 'sessionId', 'maps');
        if (method !== 'getSession') requireStringField(request.operationId, 'operationId', 'maps');
        if (method === 'navigate' || method === 'reroute') {
          request = { ...request, destination: normalizeMapsDestination(request.destination) };
          if (!MAPS_MODES.includes(request.travelMode))
            throw mapsHostError(new Error('Invalid Maps travelMode'));
        }
        if (method === 'navigate') owners.set(request.targetId, request.sessionId);
        else if (owners.get(request.targetId) !== request.sessionId) {
          throw mapsHostError(
            new Error('Maps session belongs to another host or instance'),
            'invalid-state',
          );
        }
      }
      let result;
      try {
        result = await capability[method](request);
      } catch (cause) {
        if (disposed)
          throw mapsHostError(new Error('Maps host was replaced'), 'service-unavailable');
        throw mapsHostError(cause);
      }
      if (disposed) throw mapsHostError(new Error('Maps host was replaced'), 'service-unavailable');
      if (method === 'getCapabilities') {
        if (
          typeof result?.supported !== 'boolean' ||
          !Array.isArray(result.travelModes) ||
          result.travelModes.some((mode) => !MAPS_MODES.includes(mode))
        ) {
          throw mapsHostError(new Error('Invalid Maps capabilities'));
        }
        return {
          type: 'Maps',
          data: {
            type: 'Capabilities',
            data: {
              supported: result.supported,
              travelModes: result.supported ? [...new Set(result.travelModes)] : [],
            },
          },
        };
      }
      const snapshot = normalizeMapsSnapshot(result, request.sessionId);
      return { type: 'Maps', data: { type: 'Session', data: snapshot } };
    },
  };
}

function normalizeHostCapabilities(
  capabilities,
  eventTarget = null,
  previousCleanup = null,
  previousMaps = null,
  onMapsInterrupted = null,
) {
  const normalizedCapabilities = ensureHostCapabilitiesObject(capabilities);
  const defaultMediaCapability = createDefaultBrowserMediaCapability(eventTarget);
  if (!normalizedCapabilities && !defaultMediaCapability) {
    return null;
  }

  const maps =
    previousMaps?.source && previousMaps.source === normalizedCapabilities?.maps
      ? previousMaps
      : createMapsHostCapability(normalizedCapabilities?.maps, onMapsInterrupted);
  let statusBarQueue = Promise.resolve(previousCleanup);
  let lastStatusBarRequest = null;
  let disposed = false;
  let cleanup = null;
  let statusBarGeneration = 0;
  const releaseStatusBar = () => {
    statusBarGeneration++;
    const release = statusBarQueue
      .then(async () => {
        const hook = normalizedCapabilities?.window?.setPreferredStatusBarVisibility;
        if (lastStatusBarRequest?.active && typeof hook === 'function') {
          await hook({ ...lastStatusBarRequest, active: false, queryOnly: false });
        }
        lastStatusBarRequest = null;
      })
      .catch((error) => console.error('InkView status bar release failed.', error));
    statusBarQueue = release;
    return release;
  };

  return {
    mapsHost: maps,
    acceptMapsEvent: (detail) => maps.acceptEvent(detail),
    release() {
      return Promise.all([releaseStatusBar(), maps.release()]);
    },
    dispose(retainedMaps = null) {
      if (cleanup) return cleanup;
      disposed = true;
      cleanup = Promise.all([
        releaseStatusBar(),
        maps.source && maps.source === retainedMaps ? null : maps.dispose(),
      ]);
      return cleanup;
    },
    async handleRequest(capability, method, requestJson) {
      if (capability === 'maps') {
        return serializeIpcResponseData(
          await maps.invoke(method, parseHostCapabilityRequest(requestJson, capability, method)),
        );
      }
      if (capability === 'window' && method === 'setPreferredStatusBarVisibility') {
        const request = parseHostCapabilityRequest(requestJson, capability, method);
        if (
          !Number.isSafeInteger(request.revision) ||
          request.revision < 1 ||
          typeof request.pageId !== 'string' ||
          typeof request.active !== 'boolean' ||
          typeof request.queryOnly !== 'boolean' ||
          !['auto', 'visible', 'hidden'].includes(request.preferredVisibility)
        ) {
          throw new TypeError('Invalid versioned status bar request.');
        }
        const generation = statusBarGeneration;
        const operation = statusBarQueue.then(async () => {
          if (disposed || generation !== statusBarGeneration) {
            throw new Error('AbortError: Status bar host has been released.');
          }
          lastStatusBarRequest = request;
          const hook = normalizedCapabilities?.window?.setPreferredStatusBarVisibility;
          const result =
            typeof hook === 'function'
              ? await hook(request)
              : { supported: false, controllable: false, visible: null };
          return serializeIpcResponseData({
            type: 'Window',
            data: { type: 'StatusBar', data: statusBarState(result, request) },
          });
        });
        statusBarQueue = operation.catch(() => {});
        return operation;
      }
      const serializer = HOST_CAPABILITY_SERIALIZERS[capability]?.[method];
      const hook =
        normalizedCapabilities?.[capability]?.[method] ||
        (capability === 'media' ? defaultMediaCapability?.[method] : undefined);
      if (capability === 'openService' && method === 'getVendorHeaders' && hook == null) {
        parseHostCapabilityRequest(requestJson, capability, method);
        return serializer({});
      }
      if (capability === 'permissions' && method === 'request' && hook == null) {
        const request = parseHostCapabilityRequest(requestJson, capability, method);
        return serializer(request.permissions.map((name) => ({ name, granted: false })));
      }
      if (typeof serializer !== 'function' || typeof hook !== 'function') {
        throw new Error(
          `${capability === 'mediaLibrary' ? 'NotSupportedError: ' : ''}Host capability ${String(capability)}.${String(method)} is not configured on Web host`,
        );
      }
      const request = parseHostCapabilityRequest(requestJson, capability, method);
      if (capability === 'speech' && method === 'writeRecognitionAudio') {
        request.bytes = Uint8Array.from(request.bytes || []);
      }
      if (capability === 'mediaLibrary' && method === 'save') {
        request.data = Uint8Array.from(request.data || []);
      }
      let result;
      try {
        result = await hook(request);
      } catch (error) {
        if (capability === 'geolocation' && method === 'reverseGeocode') {
          const code = ['UNAVAILABLE', 'TIMEOUT'].includes(error?.code)
            ? error.code
            : 'PROVIDER_ERROR';
          throw new Error(`${code}: ${error?.message || String(error)}`);
        }
        throw error;
      }
      return serializer(result, request);
    },
  };
}

function createIpcEvent(type, target, detail) {
  return {
    type,
    target: target || null,
    bubbles: false,
    cancelable: false,
    default_prevented: false,
    propagation_stopped: false,
    detail,
  };
}

function requireDetailObject(detail, eventType) {
  if (detail == null || typeof detail !== 'object' || Array.isArray(detail)) {
    throw new TypeError(
      `Host capability event \`${eventType}\` requires an object detail payload.`,
    );
  }
  return detail;
}

function requireStringField(value, fieldName, eventType) {
  if (typeof value !== 'string' || !value.trim()) {
    throw new TypeError(
      `Host capability event \`${eventType}\` requires a non-empty \`${fieldName}\`.`,
    );
  }
  return value.trim();
}

function buildSpeechSessionEvent(eventType, variant, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  return createIpcEvent(eventType, targetId, {
    type: 'Speech',
    data: {
      type: variant,
      data: { sessionId },
    },
  });
}

function buildSpeechResultEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  const alternatives = Array.isArray(payload.alternatives)
    ? payload.alternatives.map((alternative) => ({
        transcript: String(alternative?.transcript || ''),
        confidence: Number(alternative?.confidence || 0),
      }))
    : [];
  return createIpcEvent(eventType, targetId, {
    type: 'Speech',
    data: {
      type: 'Result',
      data: {
        sessionId,
        resultIndex: Math.max(0, Math.trunc(Number(payload.resultIndex) || 0)),
        isFinal: Boolean(payload.isFinal),
        alternatives,
      },
    },
  });
}

function buildSpeechResultsEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  const results = Array.isArray(payload.results)
    ? payload.results.map((result) => ({
        isFinal: Boolean(result?.isFinal),
        alternatives: Array.isArray(result?.alternatives)
          ? result.alternatives.map((alternative) => ({
              transcript: String(alternative?.transcript || ''),
              confidence: Number(alternative?.confidence || 0),
            }))
          : [],
      }))
    : [];
  return createIpcEvent(eventType, targetId, {
    type: 'Speech',
    data: {
      type: 'Results',
      data: {
        sessionId,
        resultIndex: Math.max(0, Math.trunc(Number(payload.resultIndex) || 0)),
        results,
      },
    },
  });
}

function buildSpeechErrorEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  return createIpcEvent(eventType, targetId, {
    type: 'Speech',
    data: {
      type: 'Error',
      data: {
        sessionId,
        error: String(payload.error || ''),
        message: String(payload.message || ''),
      },
    },
  });
}

function buildSpeechSynthesisEvent(eventType, variant, detail, createData) {
  const payload = requireDetailObject(detail, eventType);
  const synthesisId = requireStringField(payload.synthesisId, 'synthesisId', eventType);
  return createIpcEvent(eventType, synthesisId, {
    type: 'Speech',
    data: {
      type: variant,
      data: createData(payload, synthesisId),
    },
  });
}

function normalizeSpeechSynthesisCue(cue) {
  return {
    id: typeof cue?.id === 'string' ? cue.id : '',
    text: String(cue?.text || ''),
    startTimeMs: Math.max(0, Math.trunc(Number(cue?.startTimeMs) || 0)),
    endTimeMs: Math.max(0, Math.trunc(Number(cue?.endTimeMs) || 0)),
    charIndex: cue?.charIndex == null ? null : Math.max(0, Math.trunc(Number(cue.charIndex) || 0)),
    charLength:
      cue?.charLength == null ? null : Math.max(0, Math.trunc(Number(cue.charLength) || 0)),
  };
}

function buildGeolocationPositionEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const watchId = Math.trunc(Number(payload.watchId) || 0);
  return createIpcEvent(eventType, targetId, {
    type: 'Geolocation',
    data: {
      type: 'Position',
      data: {
        watchId,
        position: {
          coords: {
            latitude: normalizeFiniteNumber(payload.coords?.latitude, 0),
            longitude: normalizeFiniteNumber(payload.coords?.longitude, 0),
            accuracy: normalizeFiniteNumber(payload.coords?.accuracy, 0),
            altitude: normalizeOptionalFiniteNumber(payload.coords?.altitude),
            altitudeAccuracy: normalizeOptionalFiniteNumber(payload.coords?.altitudeAccuracy),
            heading: normalizeOptionalFiniteNumber(payload.coords?.heading),
            speed: normalizeOptionalFiniteNumber(payload.coords?.speed),
          },
          timestamp: normalizeFiniteNumber(payload.timestamp, 0),
        },
      },
    },
  });
}

function buildGeolocationErrorEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const watchId = Math.trunc(Number(payload.watchId) || 0);
  return createIpcEvent(eventType, targetId, {
    type: 'Geolocation',
    data: {
      type: 'Error',
      data: {
        watchId,
        code: Math.max(1, Math.min(3, Math.trunc(Number(payload.code) || 0))),
        message: String(payload.message || ''),
      },
    },
  });
}

function buildSensorSessionEvent(category, eventType, variant, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  return createIpcEvent(eventType, targetId, {
    type: category,
    data: {
      type: variant,
      data: { sessionId },
    },
  });
}

function buildSensorReadingEvent(category, eventType, detail, valueFields) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  const data = {
    sessionId,
    timestamp: Number(payload.timestamp || 0),
  };
  for (const fieldName of valueFields) {
    data[fieldName] = Number(payload[fieldName] || 0);
  }
  return createIpcEvent(eventType, targetId, {
    type: category,
    data: {
      type: 'Reading',
      data,
    },
  });
}

function buildSensorErrorEvent(category, eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const sessionId = requireStringField(payload.sessionId, 'sessionId', eventType);
  return createIpcEvent(eventType, targetId, {
    type: category,
    data: {
      type: 'Error',
      data: {
        sessionId,
        error: String(payload.error || ''),
        message: String(payload.message || ''),
      },
    },
  });
}

function buildBatteryStatusChangeEvent(eventType, detail) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  const status = normalizeBatteryStatus(payload, `host event \`${eventType}\``);
  return createIpcEvent(eventType, targetId, {
    type: 'Battery',
    data: {
      type: 'StatusChange',
      data: {
        charging: status.charging,
        chargingTime: status.chargingTime,
        dischargingTime: status.dischargingTime,
        level: status.level,
      },
    },
  });
}

function buildMediaRecordingEvent(eventType, variant, detail, data) {
  const payload = requireDetailObject(detail, eventType);
  const targetId = requireStringField(payload.targetId, 'targetId', eventType);
  return createIpcEvent(eventType, targetId, {
    type: 'Media',
    data:
      data == null
        ? { type: variant }
        : {
            type: variant,
            data,
          },
  });
}

const HOST_CAPABILITY_EVENT_BUILDERS = {
  'maps.sessionchange': (detail) => {
    const payload = requireDetailObject(detail, 'maps.sessionchange');
    return createIpcEvent(
      'maps.sessionchange',
      requireStringField(payload.targetId, 'targetId', 'maps.sessionchange'),
      {
        type: 'Maps',
        data: { type: 'SessionChange', data: normalizeMapsSnapshot(payload.snapshot) },
      },
    );
  },
  'window.statusBarChange': (detail) => {
    const payload = requireDetailObject(detail, 'window.statusBarChange');
    const pageId = requireStringField(payload.pageId, 'pageId', 'window.statusBarChange');
    if (!Number.isSafeInteger(payload.revision) || payload.revision < 1) {
      throw new TypeError('Status bar events require the originating request revision.');
    }
    return createIpcEvent('statusbarchange', pageId, {
      type: 'Window',
      data: {
        type: 'StatusBarChanged',
        data: {
          pageId,
          revision: payload.revision,
          state: statusBarState(payload.state, { ...payload.state, active: true }),
        },
      },
    });
  },
  'speech.synthesisChunk': (detail) =>
    buildSpeechSynthesisEvent('speech.synthesisChunk', 'SynthesisChunk', detail, (payload, id) => {
      const audio = cloneUint8Array(payload.audio);
      if (!audio) {
        throw new TypeError(
          'Host capability event `speech.synthesisChunk` requires binary `audio`.',
        );
      }
      return {
        synthesisId: id,
        sequence: Math.max(0, Math.trunc(Number(payload.sequence) || 0)),
        audio: Array.from(audio),
        cues: Array.isArray(payload.cues) ? payload.cues.map(normalizeSpeechSynthesisCue) : [],
      };
    }),
  'speech.synthesisEnd': (detail) =>
    buildSpeechSynthesisEvent('speech.synthesisEnd', 'SynthesisEnd', detail, (payload, id) => ({
      synthesisId: id,
      durationMs: Math.max(0, Math.trunc(Number(payload.durationMs) || 0)),
    })),
  'speech.synthesisError': (detail) =>
    buildSpeechSynthesisEvent('speech.synthesisError', 'SynthesisError', detail, (payload, id) => ({
      synthesisId: id,
      error: String(payload.error || ''),
      message: String(payload.message || ''),
    })),
  'speech.synthesisAborted': (detail) =>
    buildSpeechSynthesisEvent(
      'speech.synthesisAborted',
      'SynthesisAborted',
      detail,
      (_payload, id) => ({ synthesisId: id }),
    ),
  'speech.start': (detail) => buildSpeechSessionEvent('speech.start', 'Start', detail),
  'speech.audiostart': (detail) =>
    buildSpeechSessionEvent('speech.audiostart', 'AudioStart', detail),
  'speech.soundstart': (detail) =>
    buildSpeechSessionEvent('speech.soundstart', 'SoundStart', detail),
  'speech.speechstart': (detail) =>
    buildSpeechSessionEvent('speech.speechstart', 'SpeechStart', detail),
  'speech.result': (detail) => buildSpeechResultEvent('speech.result', detail),
  'speech.results': (detail) => buildSpeechResultsEvent('speech.results', detail),
  'speech.nomatch': (detail) => buildSpeechSessionEvent('speech.nomatch', 'NoMatch', detail),
  'speech.error': (detail) => buildSpeechErrorEvent('speech.error', detail),
  'speech.speechend': (detail) => buildSpeechSessionEvent('speech.speechend', 'SpeechEnd', detail),
  'speech.soundend': (detail) => buildSpeechSessionEvent('speech.soundend', 'SoundEnd', detail),
  'speech.audioend': (detail) => buildSpeechSessionEvent('speech.audioend', 'AudioEnd', detail),
  'speech.end': (detail) => buildSpeechSessionEvent('speech.end', 'End', detail),
  'geolocation.position': (detail) => buildGeolocationPositionEvent('geolocation.position', detail),
  'geolocation.error': (detail) => buildGeolocationErrorEvent('geolocation.error', detail),
  'permissions.change': (detail) => {
    const payload = requireDetailObject(detail, 'permissions.change');
    if (
      !['geolocation', 'camera', 'microphone'].includes(payload.name) ||
      !['prompt', 'granted', 'denied'].includes(payload.state) ||
      typeof payload.targetId !== 'string'
    ) {
      throw new TypeError('Invalid permission change.');
    }
    return createIpcEvent('permissions.change', null, { type: 'Permissions', data: payload });
  },
  'battery.statuschange': (detail) => buildBatteryStatusChangeEvent('battery.statuschange', detail),
  'absoluteOrientation.activate': (detail) =>
    buildSensorSessionEvent(
      'AbsoluteOrientation',
      'absoluteOrientation.activate',
      'Activate',
      detail,
    ),
  'absoluteOrientation.reading': (detail) =>
    buildSensorReadingEvent('AbsoluteOrientation', 'absoluteOrientation.reading', detail, [
      'x',
      'y',
      'z',
      'w',
    ]),
  'absoluteOrientation.error': (detail) =>
    buildSensorErrorEvent('AbsoluteOrientation', 'absoluteOrientation.error', detail),
  'accelerometer.activate': (detail) =>
    buildSensorSessionEvent('Accelerometer', 'accelerometer.activate', 'Activate', detail),
  'accelerometer.reading': (detail) =>
    buildSensorReadingEvent('Accelerometer', 'accelerometer.reading', detail, ['x', 'y', 'z']),
  'accelerometer.error': (detail) =>
    buildSensorErrorEvent('Accelerometer', 'accelerometer.error', detail),
  'gyroscope.activate': (detail) =>
    buildSensorSessionEvent('Gyroscope', 'gyroscope.activate', 'Activate', detail),
  'gyroscope.reading': (detail) =>
    buildSensorReadingEvent('Gyroscope', 'gyroscope.reading', detail, ['x', 'y', 'z']),
  'gyroscope.error': (detail) => buildSensorErrorEvent('Gyroscope', 'gyroscope.error', detail),
  'magnetometer.activate': (detail) =>
    buildSensorSessionEvent('Magnetometer', 'magnetometer.activate', 'Activate', detail),
  'magnetometer.reading': (detail) =>
    buildSensorReadingEvent('Magnetometer', 'magnetometer.reading', detail, ['x', 'y', 'z']),
  'magnetometer.error': (detail) =>
    buildSensorErrorEvent('Magnetometer', 'magnetometer.error', detail),
  'media.mediaTrackStarted': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaTrackStarted');
    return buildMediaRecordingEvent('media', 'MediaTrackStarted', detail, {
      streamId: String(payload.streamId || ''),
      trackId: String(payload.trackId || ''),
    });
  },
  'media.mediaTrackEnded': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaTrackEnded');
    return buildMediaRecordingEvent('media', 'MediaTrackEnded', detail, {
      streamId: String(payload.streamId || ''),
      trackId: String(payload.trackId || ''),
    });
  },
  'media.mediaTrackMuted': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaTrackMuted');
    return buildMediaRecordingEvent('media', 'MediaTrackMuted', detail, {
      streamId: String(payload.streamId || ''),
      trackId: String(payload.trackId || ''),
    });
  },
  'media.mediaTrackUnmuted': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaTrackUnmuted');
    return buildMediaRecordingEvent('media', 'MediaTrackUnmuted', detail, {
      streamId: String(payload.streamId || ''),
      trackId: String(payload.trackId || ''),
    });
  },
  'media.mediaTrackError': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaTrackError');
    return buildMediaRecordingEvent('media', 'MediaTrackError', detail, {
      streamId: String(payload.streamId || ''),
      trackId: String(payload.trackId || ''),
      message: String(payload.message || ''),
    });
  },
  'media.mediaRecorderStarted': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderStarted');
    return buildMediaRecordingEvent('media', 'MediaRecorderStarted', detail, {
      recorderId: String(payload.recorderId || ''),
    });
  },
  'media.mediaRecorderData': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderData');
    const bytes = cloneUint8Array(payload.bytes ?? payload.data ?? payload.buffer);
    if (!bytes) {
      throw new TypeError(
        'Host capability event `media.mediaRecorderData` requires binary `bytes`.',
      );
    }
    return buildMediaRecordingEvent('media', 'MediaRecorderData', detail, {
      recorderId: String(payload.recorderId || ''),
      bytes: Array.from(bytes),
      mimeType: String(payload.mimeType || ''),
      isLastChunk: Boolean(payload.isLastChunk),
      ...(typeof payload.voiceActive === 'boolean' ? { voiceActive: payload.voiceActive } : {}),
    });
  },
  'media.mediaRecorderPaused': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderPaused');
    return buildMediaRecordingEvent('media', 'MediaRecorderPaused', detail, {
      recorderId: String(payload.recorderId || ''),
    });
  },
  'media.mediaRecorderResumed': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderResumed');
    return buildMediaRecordingEvent('media', 'MediaRecorderResumed', detail, {
      recorderId: String(payload.recorderId || ''),
    });
  },
  'media.mediaRecorderStopped': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderStopped');
    return buildMediaRecordingEvent('media', 'MediaRecorderStopped', detail, {
      recorderId: String(payload.recorderId || ''),
      mimeType: payload.mimeType == null ? null : String(payload.mimeType),
    });
  },
  'media.mediaRecorderError': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaRecorderError');
    return buildMediaRecordingEvent('media', 'MediaRecorderError', detail, {
      recorderId: String(payload.recorderId || ''),
      message: String(payload.message || ''),
    });
  },
  'media.mediaDevicesChanged': (detail) => {
    const payload = requireDetailObject(detail, 'media.mediaDevicesChanged');
    return buildMediaRecordingEvent('media', 'MediaDevicesChanged', detail, {
      devices: Array.isArray(payload.devices)
        ? payload.devices.map((device) => ({
            deviceId: String(device?.deviceId || ''),
            kind: String(device?.kind || ''),
            label: String(device?.label || ''),
            groupId: String(device?.groupId || ''),
          }))
        : [],
    });
  },
};

const HOST_CAPABILITY_EVENT_TYPES = Object.keys(HOST_CAPABILITY_EVENT_BUILDERS);

// randomUUID is restricted to secure contexts; getRandomValues also works in
// HTTP hosts. Keep CSPRNG entropy and the UUID v4/variant bits in both paths.
function createHostStreamId() {
  const crypto = globalThis.crypto;
  if (typeof crypto?.randomUUID === 'function') return crypto.randomUUID();
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

// Raw text transport shared by MessageStream and SourceStream. Consumer wrappers
// own their lifecycle; this layer only assigns an ID and sends ordered envelopes.
// Values match the Wasm InkWebStreamKind / InkWebStreamAction enums.
const HOST_STREAM_KINDS = { message: 0, source: 1 };
const HOST_STREAM_ACTIONS = { open: 0, write: 1, close: 2, abort: 3 };

class InkHostStream {
  #rawView;
  #binding;
  #isDestroyed;

  constructor(rawView, kind, options, isDestroyed) {
    this.#rawView = rawView;
    this.#isDestroyed = isDestroyed;
    this.#binding = isDestroyed()
      ? null
      : rawView.bindStream(
          createHostStreamId(),
          HOST_STREAM_KINDS[kind],
          options.origin,
          options.lastEventId,
          kind === 'source' ? JSON.stringify(options) : null,
        );
  }

  get destroyed() {
    const destroyed = this.#isDestroyed();
    if (destroyed) this.#dispose();
    return destroyed;
  }

  #dispose() {
    this.#binding?.free();
    this.#binding = null;
  }

  send(action, chunk = null) {
    if (this.destroyed) throw new Error('InkView is destroyed');
    try {
      this.#rawView.streamEventText(this.#binding, HOST_STREAM_ACTIONS[action], chunk);
    } catch (error) {
      if (action === 'open') this.#dispose();
      throw error;
    }
    if (action === 'close' || action === 'abort' || (action === 'open' && chunk !== null)) {
      this.#dispose();
    }
  }

  write(chunk) {
    this.send('write', chunk);
  }
  close() {
    this.send('close');
  }
}

class InkHostMessageStream {
  #rawStream;
  #requestRender;
  #closed;

  constructor(rawStream, requestRender) {
    this.#rawStream = rawStream;
    this.#requestRender = requestRender;
    this.#closed = false;
  }

  write(chunk) {
    if (typeof chunk !== 'string') {
      throw new TypeError('`chunk` must be a string.');
    }
    if (this.#rawStream.destroyed) throw new Error('InkView is destroyed');
    if (this.#closed) throw new Error('MessageStream is already closed');
    this.#rawStream.write(chunk);
    this.#requestRender();
  }

  close() {
    if (this.#closed || this.#rawStream.destroyed) {
      return;
    }
    this.#rawStream.close();
    this.#closed = true;
    this.#requestRender();
  }
}

export async function initInk(options = {}) {
  if (options.requestInterceptor) {
    setInkRequestInterceptor(options.requestInterceptor);
  } else if (options.proxyUrl) {
    setInkRequestInterceptor(createProxyUrlResolver(options));
  }

  if (!bindingsPromise) {
    const initInput =
      options.wasmUrl || options.moduleOrPath || new URL('./pkg/ink_web_bg.wasm', import.meta.url);
    bindingsPromise = initInkWasm(initInput).then(() => {
      setWebAudioAssets(new URL('./audio/', import.meta.url).href);
      return {
        InkWebView: RawInkWebView,
        getInkBundleVersion: getInkBundleVersionFromWasm,
        getInkVersion: getInkVersionFromWasm,
        parseAixManifest,
        satisfiesInkEngine: satisfiesInkEngineFromWasm,
      };
    });
  }

  return bindingsPromise;
}

export function getInkVersion() {
  return getInkVersionFromWasm();
}

export function getInkBundleVersion() {
  return getInkBundleVersionFromWasm();
}

/**
 * Parses an AIX package or an unpacked application file collection.
 *
 * Binary inputs are treated as `.aix` package bytes. Maps, entry arrays, and
 * plain objects are treated as files rooted at the application directory.
 */
export function parseAixManifest(source) {
  const packageBytes = cloneUint8Array(source);
  if (packageBytes) {
    return parseAixManifestBytesFromWasm(packageBytes);
  }
  return parseAixManifestFilesFromWasm(normalizeBundleFiles(source));
}

/**
 * Returns whether the Ink runtime version satisfies the supplied AIX
 * engine range.
 *
 * The engine range lets a package declare which Ink runtime versions it is
 * compatible with. Hosts can use this helper to preflight compatibility before
 * calling `open()` or `openBundle()`.
 *
 * Common range examples include an exact version like `0.17.0`, a caret range
 * like `^0.17.0`, a tilde range like `~0.17.0`, or comparator ranges such as
 * `>=0.17.0 <0.18.0`.
 *
 * Example:
 * ```js
 * const engineRange = packageManifest.engine;
 * if (!satisfiesInkEngine(engineRange)) {
 *   console.warn('Skip incompatible package:', engineRange);
 *   return;
 * }
 *
 * await inkView.open(aixPath);
 * ```
 */
export function satisfiesInkEngine(range) {
  if (typeof range !== 'string') {
    throw new TypeError('`range` must be a string.');
  }
  return satisfiesInkEngineFromWasm(range);
}

const HOST_ERROR_NAMES = new Set([
  'NotSupportedError',
  'NotAllowedError',
  'InvalidStateError',
  'AbortError',
  'TimeoutError',
  'NetworkError',
  'DataError',
  'OperationError',
  'QuotaExceededError',
]);

function serializeHostJson(value) {
  const seen = new Set();
  const visit = (value, depth) => {
    if (value === null || typeof value === 'string' || typeof value === 'boolean') return value;
    if (typeof value === 'number' && Number.isFinite(value)) return value;
    if (!value || typeof value !== 'object' || depth > 64 || seen.has(value))
      throw new DOMException('Expected finite, acyclic JSON', 'DataError');
    if (
      !Array.isArray(value) &&
      Object.getPrototypeOf(value) !== Object.prototype &&
      Object.getPrototypeOf(value) !== null
    )
      throw new DOMException('Expected plain JSON data', 'DataError');
    seen.add(value);
    const result = Array.isArray(value)
      ? value.map((child) => visit(child, depth + 1))
      : Object.fromEntries(
          Object.entries(value).map(([key, child]) => [key, visit(child, depth + 1)]),
        );
    seen.delete(value);
    return result;
  };
  const serialized = JSON.stringify(visit(value, 0));
  if (new TextEncoder().encode(serialized).length > 1024 * 1024)
    throw new DOMException('Host data exceeds size limit', 'QuotaExceededError');
  return serialized;
}

function hostServiceError(value) {
  try {
    const detail = typeof value === 'string' ? JSON.parse(value) : value;
    if (HOST_ERROR_NAMES.has(detail?.name))
      return new DOMException(String(detail.message || '').slice(0, 4096), detail.name);
  } catch (_) {
    /* Opaque transport failures do not expose private provider details. */
  }
  return new DOMException('Host provider operation failed', 'OperationError');
}

class HostProviderBinding {
  #raw;
  #provider;
  #render;
  #active = new Map();
  #closed = false;
  #cleanup;
  constructor(raw, provider, render) {
    this.#raw = raw;
    this.#provider = provider;
    this.#render = render;
    raw.bindHostProvider(async (serialized) => {
      const event = JSON.parse(serialized);
      const key = `${event.realm}:${event.id}`;
      if (event.type === 'cancel') {
        this.#active.get(key)?.abort();
        this.#active.delete(key);
        return;
      }
      if (event.type === 'release') {
        for (const [id, controller] of this.#active) {
          if (id.startsWith(`${event.realm}:`)) {
            controller.abort();
            this.#active.delete(id);
          }
        }
        try {
          await provider.release?.({ session: event.session, realm: event.realm });
        } catch (_) {
          /* Cleanup cannot prevent realm destruction. */
        }
        return;
      }
      if (event.type !== 'request' || this.#closed)
        return JSON.stringify({
          Err: { name: 'NetworkError', message: 'Host provider disconnected' },
        });
      const request = event.request;
      const requestKey = `${request.realm}:${request.id}`;
      const controller = new AbortController();
      this.#active.set(requestKey, controller);
      try {
        const result = await provider.request(Object.freeze(request), {
          signal: controller.signal,
          onProgress: (value) => {
            if (!this.#closed && !controller.signal.aborted) {
              raw.reportHostProgress(request.realm, request.id, JSON.stringify(value));
              render();
            }
          },
        });
        return JSON.stringify({ Ok: result === undefined ? null : result });
      } catch (value) {
        const failure = hostServiceError(value);
        return JSON.stringify({ Err: { name: failure.name, message: failure.message } });
      } finally {
        this.#active.delete(requestKey);
        if (!this.#closed) render();
      }
    });
  }
  async connect() {
    const observer = Object.freeze({
      update: (snapshot) => {
        if (!this.#closed) {
          this.#raw.updateHostProvider(JSON.stringify(snapshot));
          this.#render();
        }
      },
      patchContext: (patch) => {
        if (!this.#closed) {
          this.#raw.patchHostContext(JSON.stringify(patch));
          this.#render();
        }
      },
      notify: (event) => {
        if (!this.#closed) {
          this.#raw.notifyHostInvocation(JSON.stringify(event));
          this.#render();
        }
      },
      disconnect: () => this.dispose(),
    });
    try {
      const result = await this.#provider.connect(observer);
      if (this.#closed) {
        result?.dispose?.();
        return;
      }
      this.#cleanup = result?.dispose;
      if (result?.snapshot) observer.update(result.snapshot);
    } catch (failure) {
      this.dispose();
      throw hostServiceError(failure);
    }
  }
  dispose() {
    if (this.#closed) return;
    this.#closed = true;
    for (const controller of this.#active.values()) controller.abort();
    this.#active.clear();
    this.#raw.clearHostProvider();
    try {
      this.#cleanup?.();
    } catch (_) {
      /* Continue instance cleanup. */
    }
    this.#render();
  }
}

class AppModelContext extends EventTarget {
  #raw;
  #render;
  #closed = false;
  #watch;
  #revision;
  #pending = new Map();
  #handler;
  constructor(raw, render) {
    super();
    this.#raw = raw;
    this.#render = render;
    this.#watch = setInterval(() => {
      if (this.#closed) return;
      try {
        const snapshot = this.#command({ type: 'tools' });
        if (this.#revision !== snapshot.revision) {
          this.#revision = snapshot.revision;
          this.dispatchEvent(new Event('toolchange'));
        }
      } catch (_) {
        /* View teardown closes this facade. */
      }
    }, 50);
  }
  #command(command) {
    if (this.#closed) throw new DOMException('View model context is closed', 'InvalidStateError');
    const encoded = JSON.stringify(command);
    if (this.#closed) throw new DOMException('View model context is closed', 'InvalidStateError');
    const result = JSON.parse(this.#raw.agentCommand(encoded));
    if (result.Err) throw new DOMException(result.Err.message, result.Err.name);
    return result.Ok;
  }
  async getTools() {
    return this.#command({ type: 'tools' }).tools;
  }
  get ontoolchange() {
    return this.#handler || null;
  }
  set ontoolchange(handler) {
    if (this.#handler) this.removeEventListener('toolchange', this.#handler);
    this.#handler = typeof handler === 'function' ? handler : undefined;
    if (this.#handler) this.addEventListener('toolchange', this.#handler);
  }
  executeTool(tool, input = {}, options = {}) {
    return new Promise((resolve, reject) => {
      if (!options || typeof options !== 'object')
        throw new TypeError('Expected tool call options');
      options = { ...options };
      const timeout = options.timeoutMs ?? 30000;
      if (!Number.isInteger(timeout) || timeout < 1 || timeout > 120000)
        throw new TypeError('timeoutMs must be an integer from 1 to 120000');
      if (options.signal !== undefined && !(options.signal instanceof AbortSignal))
        throw new TypeError('signal must be an AbortSignal');
      if (options.signal?.aborted) throw new DOMException('Tool call aborted', 'AbortError');
      const id = this.#command({ type: 'execute', tool, input });
      let timer;
      const finish = (value, error, cancel = false) => {
        if (!this.#pending.delete(id)) return;
        clearTimeout(timer);
        clearTimeout(deadline);
        options.signal?.removeEventListener('abort', abort);
        if (cancel && !this.#closed) {
          try {
            this.#command({ type: 'cancelTool', id });
          } catch (_) {
            /* Local settlement still completes. */
          }
        }
        if (error) reject(error);
        else resolve(value);
      };
      const abort = () =>
        finish(undefined, new DOMException('Tool call aborted', 'AbortError'), true);
      const deadline = setTimeout(
        () => finish(undefined, new DOMException('Tool call timed out', 'TimeoutError'), true),
        timeout,
      );
      this.#pending.set(id, () =>
        finish(undefined, new DOMException('View destroyed', 'AbortError'), true),
      );
      options.signal?.addEventListener('abort', abort, { once: true });
      if (options.signal?.aborted) {
        abort();
        return;
      }
      const poll = () => {
        if (!this.#pending.has(id)) return;
        try {
          const outcome = this.#command({ type: 'pollTool', id });
          if (outcome) {
            finish(
              outcome.Ok,
              outcome.Err ? new DOMException(outcome.Err.message, outcome.Err.name) : undefined,
            );
            return;
          }
          this.#render();
          timer = setTimeout(poll, 8);
        } catch (error) {
          finish(undefined, error, true);
        }
      };
      poll();
    });
  }
  dispose() {
    if (this.#closed) return;
    for (const cancel of [...this.#pending.values()]) cancel();
    this.#closed = true;
    clearInterval(this.#watch);
    this.ontoolchange = null;
  }
}

function instantiateInkWebView(
  bindings,
  {
    width,
    height,
    scaleFactor = 1,
    appFps = 60,
    layoutMode = 'bounded',
    themeName = null,
    themeCss = null,
    systemAgent = false,
    permissionChecks = false,
    permissionRequests = false,
    loopbackRoutingPolicy = 'default-transport',
    hostPackages = [],
    hostFontsDir = null,
    displayColor = normalizeDisplayColor(),
    scriptExecution = normalizeScriptExecutionOptions(),
  },
) {
  return new bindings.InkWebView(
    width,
    height,
    scaleFactor,
    appFps,
    layoutMode,
    themeName,
    themeCss,
    systemAgent,
    permissionChecks,
    permissionRequests,
    loopbackRoutingPolicy,
    configuredNavigatorHost,
    hostPackages,
    hostFontsDir,
    displayColor.mode,
    displayColor.bits,
    scriptExecution,
  );
}

export class InkView {
  #appModelContext;
  get modelContext() {
    if (this.#destroyed) throw new DOMException('View is destroyed', 'InvalidStateError');
    if (!this.#appModelContext)
      this.#appModelContext = new AppModelContext(this.#rawView, () => this.requestRender());
    return this.#appModelContext;
  }
  setAgentProvider(provider) {
    return this.setHostProvider(provider);
  }
  static async create(options) {
    const config = options || {};
    validateTelemetryProvider(config.telemetryProvider);
    const width = Number(config.width);
    const layoutMode = normalizeLayoutMode(config.layoutMode);
    const themeName = normalizeThemeName(config.themeName);
    const themeCss = normalizeThemeCss(config.themeCss);
    const displayColor = normalizeDisplayColor(config.displayColor);
    const height = Number(config.height);
    const scaleFactor = normalizeScaleFactor(config.scaleFactor);
    const appFps = normalizeAppFps(config.appFps);
    const scriptExecution = normalizeScriptExecutionOptions(config.scriptExecution);
    const loopbackRoutingPolicy = normalizeLoopbackRoutingPolicy(config.loopbackRoutingPolicy);
    if (!Number.isFinite(width)) {
      throw new Error('`width` is a required numeric value.');
    }
    if (layoutMode === 'bounded' && !Number.isFinite(height)) {
      throw new Error('`height` is required when `layoutMode` is `bounded`.');
    }
    const initialHeight =
      layoutMode === 'width-constrained-auto-height' && !Number.isFinite(height) ? 1 : height;

    const bindings = await initInk(config.wasm);
    const physicalWidth = Math.max(1, Math.round(width * scaleFactor));
    const initialHeightRounder =
      layoutMode === 'width-constrained-auto-height' ? Math.ceil : Math.round;
    const physicalHeight = Math.max(1, initialHeightRounder(initialHeight * scaleFactor));
    const rawView = instantiateInkWebView(bindings, {
      width: physicalWidth,
      height: physicalHeight,
      scaleFactor,
      appFps,
      layoutMode,
      themeName,
      themeCss,
      systemAgent: Boolean(config.systemAgent),
      permissionChecks: Boolean(config.permissionChecks),
      permissionRequests: Boolean(config.permissionRequests),
      loopbackRoutingPolicy,
      hostPackages: normalizeHostPackages(config.hostPackages),
      hostFontsDir: normalizeHostFontsDir(config.hostFontsDir),
      displayColor,
      scriptExecution,
    });
    let view;
    try {
      view = new InkView(rawView, config);
    } catch (failure) {
      rawView.destroy();
      throw failure;
    }
    if (config.hostProvider) {
      try {
        await view.setHostProvider(config.hostProvider);
      } catch (failure) {
        view.destroy();
        throw failure;
      }
    }
    const initialSurface =
      config.surface || (config.canvas ? { type: 'html-canvas', canvas: config.canvas } : null);
    if (initialSurface) {
      view.attachSurface(initialSurface);
    }
    if (config.autoRender) {
      view.startRendering();
    }

    return view;
  }

  #rawView;
  #canvas;
  #surface;
  #animationFrameApi;
  #frameHandle;
  #rendering;
  #autoRender;
  #closeRequested;
  #destroyed;
  #domCleanup;
  #onCloseRequested;
  #onClosed;
  #clearOnDestroy;
  #logicalWidth;
  #logicalHeight;
  #boundedHeight;
  #layoutMode;
  #latestContentSize;
  #pendingAutoHeightContentSize;
  #resizeSnapshot;
  #scaleFactor;
  #surfaceBinding;
  #onContentSizeChanged;
  #onMessage;
  #onPerformanceEntry;
  #telemetryProvider = null;
  #telemetryDelivery = null;
  #onOpenRequested;
  #hostCapabilitiesTarget;
  #hostCapabilityController = null;
  #hostCapabilityCleanup = null;
  #hostProviderBinding = null;

  constructor(rawView, options = {}) {
    validateTelemetryProvider(options.telemetryProvider);
    this.#rawView = rawView;
    this.#canvas = options.canvas || null;
    this.#surface = null;
    this.#animationFrameApi = ensureAnimationFrameApi();
    this.#frameHandle = null;
    this.#rendering = false;
    this.#autoRender = false;
    this.#closeRequested = false;
    this.#destroyed = false;
    this.#domCleanup = null;
    this.#onCloseRequested = null;
    this.#onClosed = null;
    this.#clearOnDestroy = options.clearOnDestroy !== false;
    this.#logicalWidth = Number(options.width) || 1;
    this.#logicalHeight = Number(options.height) || 1;
    this.#boundedHeight = Number(options.height) || 1;
    this.#layoutMode = normalizeLayoutMode(options.layoutMode);
    this.#latestContentSize = null;
    this.#pendingAutoHeightContentSize = null;
    this.#resizeSnapshot = null;
    this.#scaleFactor = normalizeScaleFactor(options.scaleFactor);
    this.#surfaceBinding = null;
    this.#onContentSizeChanged = null;
    this.#onMessage = null;
    this.#onPerformanceEntry = null;
    this.#onOpenRequested = null;
    this.#hostCapabilitiesTarget = new EventTarget();
    this.#bindHostCapabilityEvents();
    this.onContentSizeChanged = options.onContentSizeChanged || null;
    this.onMessage = options.onMessage || null;
    this.onPerformanceEntry = options.onPerformanceEntry || null;
    this.onOpenRequested = options.onOpenRequested || null;
    this.setHostCapabilities(options.hostCapabilities || null);
    this.setTelemetryProvider(options.telemetryProvider || null);
  }

  #clearSurfaceContents() {
    const clearTarget = (target) => {
      if (!target || typeof target.getContext !== 'function') {
        return;
      }

      const context = target.getContext('2d');
      if (!context || typeof context.clearRect !== 'function') {
        return;
      }

      if (typeof context.save === 'function') {
        context.save();
      }
      if (typeof context.setTransform === 'function') {
        context.setTransform(1, 0, 0, 1, 0, 0);
      } else if (typeof context.resetTransform === 'function') {
        context.resetTransform();
      }
      context.clearRect(0, 0, Number(target.width) || 0, Number(target.height) || 0);
      if (typeof context.restore === 'function') {
        context.restore();
      }
    };

    clearTarget(this.#canvas);
    if (this.#surfaceBinding?.type === 'offscreen-canvas') {
      clearTarget(this.#surfaceBinding.targetCanvas);
    }
  }

  #syncSurfaceBindingSize(width, height, options = {}) {
    if (!this.#surfaceBinding || this.#surfaceBinding.type !== 'offscreen-canvas') {
      return false;
    }

    const nextWidth = Math.max(1, Number(width) || 1);
    const nextHeight = Math.max(1, Number(height) || 1);
    const nextBitmapWidth = Math.max(1, Math.round(nextWidth * this.#scaleFactor));
    const heightRounder = options.ceilHeight ? Math.ceil : Math.round;
    const nextBitmapHeight = Math.max(1, heightRounder(nextHeight * this.#scaleFactor));
    const { backingCanvas, targetCanvas } = this.#surfaceBinding;
    const changed =
      Number(backingCanvas.width) !== nextBitmapWidth ||
      Number(backingCanvas.height) !== nextBitmapHeight ||
      Number(targetCanvas.width) !== nextBitmapWidth ||
      Number(targetCanvas.height) !== nextBitmapHeight;
    if (!changed) {
      return false;
    }

    this.#captureResizeSnapshot();
    backingCanvas.width = nextBitmapWidth;
    backingCanvas.height = nextBitmapHeight;
    targetCanvas.width = nextBitmapWidth;
    targetCanvas.height = nextBitmapHeight;
    return true;
  }

  #syncHtmlCanvasBindingSize(width, height, options = {}) {
    if (!this.#surfaceBinding || this.#surfaceBinding.type !== 'html-canvas') {
      return false;
    }

    const nextWidth = Math.max(1, Number(width) || 1);
    const nextHeight = Math.max(1, Number(height) || 1);
    const nextBitmapWidth = Math.max(1, Math.round(nextWidth * this.#scaleFactor));
    const heightRounder = options.ceilHeight ? Math.ceil : Math.round;
    const nextBitmapHeight = Math.max(1, heightRounder(nextHeight * this.#scaleFactor));
    const canvas = this.#surfaceBinding.canvas;
    let changed = false;

    if (Number(canvas.width) !== nextBitmapWidth) {
      canvas.width = nextBitmapWidth;
      changed = true;
    }
    if (Number(canvas.height) !== nextBitmapHeight) {
      canvas.height = nextBitmapHeight;
      changed = true;
    }

    if (options.updateStyleWidth && canvas.style?.width !== `${nextWidth}px`) {
      canvas.style.width = `${nextWidth}px`;
      changed = true;
    }

    if (options.updateStyleHeight && canvas.style?.height !== `${nextHeight}px`) {
      canvas.style.height = `${nextHeight}px`;
      changed = true;
    }

    if (options.updateContainerWidth && canvas.parentElement?.style?.width !== `${nextWidth}px`) {
      canvas.parentElement.style.width = `${nextWidth}px`;
      changed = true;
    }

    if (options.updateContainerHeight && canvas.parentElement?.style?.height !== 'auto') {
      canvas.parentElement.style.height = 'auto';
      changed = true;
    }

    return changed;
  }

  #syncHtmlCanvasAutoHeight(contentSize) {
    if (this.#layoutMode !== 'width-constrained-auto-height') {
      return false;
    }
    if (!this.#surfaceBinding) {
      return false;
    }

    const nextHeight = Math.max(1, Number(contentSize?.height) || 1);
    let adopted = false;
    if (this.#surfaceBinding.type === 'html-canvas') {
      adopted = this.#syncHtmlCanvasBindingSize(this.#logicalWidth, nextHeight, {
        ceilHeight: true,
        updateStyleWidth: true,
        updateStyleHeight: true,
        updateContainerWidth: true,
        updateContainerHeight: true,
      });
    } else {
      if (this.#logicalHeight === nextHeight) {
        return false;
      }
      this.#syncSurfaceBindingSize(this.#logicalWidth, nextHeight, { ceilHeight: true });
      adopted = true;
    }

    if (!adopted && this.#logicalHeight === nextHeight) {
      return false;
    }

    this.#logicalHeight = nextHeight;
    this.#syncRawViewSize(this.#logicalWidth, nextHeight, false, { ceilHeight: true });
    return true;
  }

  #deferAutoHeightContentSize(contentSize) {
    if (this.#layoutMode !== 'width-constrained-auto-height') {
      return false;
    }
    this.#pendingAutoHeightContentSize = contentSize;
    return true;
  }

  #applyPendingAutoHeightContentSize() {
    const contentSize = this.#pendingAutoHeightContentSize;
    if (!contentSize) {
      return false;
    }
    this.#pendingAutoHeightContentSize = null;
    return this.#syncHtmlCanvasAutoHeight(contentSize);
  }

  #syncBoundSurfaceSize() {
    if (this.#surfaceBinding?.type === 'html-canvas') {
      this.#syncHtmlCanvasBindingSize(this.#logicalWidth, this.#logicalHeight, {
        updateStyleWidth: true,
        updateContainerWidth: true,
      });
      return;
    }
    this.#syncSurfaceBindingSize(this.#logicalWidth, this.#logicalHeight);
  }

  #syncAutoHeightSurfaceSize() {
    if (this.#surfaceBinding?.type === 'html-canvas') {
      this.#syncHtmlCanvasBindingSize(this.#logicalWidth, this.#logicalHeight, {
        ceilHeight: true,
        updateStyleWidth: true,
        updateStyleHeight: true,
        updateContainerWidth: true,
        updateContainerHeight: true,
      });
      return;
    }
    this.#syncSurfaceBindingSize(this.#logicalWidth, this.#logicalHeight, { ceilHeight: true });
  }

  #syncSurfaceForCurrentLayoutMode() {
    if (this.#layoutMode === 'width-constrained-auto-height') {
      this.#syncAutoHeightSurfaceSize();
      return;
    }
    this.#syncBoundSurfaceSize();
  }

  #physicalWidth() {
    return Math.max(1, Math.round(this.#logicalWidth * this.#scaleFactor));
  }

  #physicalHeight(height = this.#logicalHeight) {
    const heightRounder =
      this.#layoutMode === 'width-constrained-auto-height' ? Math.ceil : Math.round;
    return Math.max(1, heightRounder((Number(height) || 1) * this.#scaleFactor));
  }

  #syncRawViewSize(
    width = this.#logicalWidth,
    height = this.#logicalHeight,
    resetScroll = false,
    options = {},
  ) {
    if (typeof this.#rawView.setViewport !== 'function') {
      return;
    }
    const physicalWidth = Math.max(1, Math.round((Number(width) || 1) * this.#scaleFactor));
    const heightRounder =
      options.ceilHeight || this.#layoutMode === 'width-constrained-auto-height'
        ? Math.ceil
        : Math.round;
    const physicalHeight = Math.max(1, heightRounder((Number(height) || 1) * this.#scaleFactor));
    if (this.#surfaceBinding?.type === 'offscreen-canvas') {
      const { backingCanvas } = this.#surfaceBinding;
      if (
        Number(backingCanvas.width) !== physicalWidth ||
        Number(backingCanvas.height) !== physicalHeight
      ) {
        this.#captureResizeSnapshot();
      }
    }
    if (resetScroll) {
      this.#rawView.setViewport(physicalWidth, physicalHeight, this.#scaleFactor, true);
      return;
    }
    this.#rawView.setViewport(physicalWidth, physicalHeight, this.#scaleFactor);
  }

  #currentContentSize() {
    if (
      typeof this.#rawView.currentContentWidth !== 'function' ||
      typeof this.#rawView.currentContentHeight !== 'function'
    ) {
      return null;
    }
    const width = Number(this.#rawView.currentContentWidth());
    const height = Number(this.#rawView.currentContentHeight());
    if (!Number.isFinite(width) || !Number.isFinite(height) || width < 0 || height < 0) {
      return null;
    }
    return { width, height };
  }

  #consumeContentSizeChanged() {
    if (typeof this.#rawView.consumeContentSizeChanged !== 'function') {
      return false;
    }
    if (!this.#rawView.consumeContentSizeChanged()) {
      return false;
    }

    const contentSize = this.#currentContentSize();
    if (!contentSize) {
      return false;
    }
    this.#latestContentSize = contentSize;
    this.#deferAutoHeightContentSize(contentSize);
    if (typeof this.#onContentSizeChanged === 'function') {
      this.#onContentSizeChanged(contentSize);
    }
    return true;
  }

  #currentMessageEvent() {
    if (typeof this.#rawView.currentMessageEventJson !== 'function') {
      return null;
    }
    const json = this.#rawView.currentMessageEventJson();
    if (!json) {
      return null;
    }
    try {
      const event = JSON.parse(json);
      if (!event || typeof event !== 'object') {
        return null;
      }
      return event;
    } catch {
      return null;
    }
  }

  #consumeMessageEvent() {
    if (typeof this.#rawView.consumeMessageEvent !== 'function') {
      return false;
    }
    let consumed = false;
    while (this.#rawView.consumeMessageEvent()) {
      const event = this.#currentMessageEvent();
      if (!event) {
        continue;
      }
      consumed = true;
      if (typeof this.#onMessage === 'function') {
        this.#onMessage(event);
      }
    }
    return consumed;
  }

  #currentPerformanceEntry() {
    if (typeof this.#rawView.currentPerformanceEntryJson !== 'function') {
      return null;
    }
    const json = this.#rawView.currentPerformanceEntryJson();
    if (!json) {
      return null;
    }
    try {
      const entry = JSON.parse(json);
      if (!entry || typeof entry !== 'object') {
        return null;
      }
      return entry;
    } catch {
      return null;
    }
  }

  #openHostOptions(options) {
    const normalized = normalizeOpenHostOptions(options);
    if (normalized && this.#telemetryProvider && options.telemetry != null) {
      normalized.telemetry = options.telemetry;
    }
    return normalized;
  }

  /** Provider callbacks run after the native drain returns. Only one batch can
   * be in flight; a slow async provider leaves the remaining data in Ink's cap.
   * Hosts own durable persistence, retry, identity and upload. */
  setTelemetryProvider(provider) {
    validateTelemetryProvider(provider);
    this.#telemetryDelivery?.close();
    if (!provider && this.#telemetryProvider) this.#rawView.disableTelemetry?.();
    this.#telemetryProvider = provider;
    this.#telemetryDelivery =
      provider && !this.#destroyed ? new TelemetryDelivery(this.#rawView, provider) : null;
    return this;
  }

  getTelemetryDiagnostics() {
    if (this.#destroyed || typeof this.#rawView.telemetryDiagnosticsJson !== 'function') return {};
    return JSON.parse(this.#rawView.telemetryDiagnosticsJson());
  }

  flushTelemetry() {
    this.#telemetryDelivery?.flush();
    return this;
  }

  #consumePerformanceEntry() {
    if (typeof this.#rawView.consumePerformanceEntry !== 'function') {
      return false;
    }
    let consumed = false;
    while (this.#rawView.consumePerformanceEntry()) {
      const entry = this.#currentPerformanceEntry();
      if (!entry) {
        continue;
      }
      consumed = true;
      if (typeof this.#onPerformanceEntry === 'function') {
        this.#onPerformanceEntry(entry);
      }
    }
    return consumed;
  }

  #consumeWindowOpenRequests() {
    if (
      typeof this.#onOpenRequested !== 'function' ||
      typeof this.#rawView.consumeWindowOpenRequestJson !== 'function'
    ) {
      return false;
    }
    let consumed = false;
    while (true) {
      const json = this.#rawView.consumeWindowOpenRequestJson();
      if (!json) {
        return consumed;
      }
      try {
        const request = JSON.parse(json);
        if (
          !request ||
          typeof request !== 'object' ||
          typeof request.url !== 'string' ||
          !WINDOW_OPEN_TARGETS.has(request.target)
        ) {
          continue;
        }
        consumed = true;
        this.#onOpenRequested(request);
      } catch {
        // Ignore malformed bridge payloads and continue draining the queue.
      }
    }
  }

  #captureResizeSnapshot() {
    if (
      this.#resizeSnapshot ||
      !this.#surfaceBinding ||
      this.#surfaceBinding.type !== 'offscreen-canvas'
    ) {
      return false;
    }

    const { targetCanvas, backingCanvas } = this.#surfaceBinding;
    const sourceCanvas = targetCanvas || backingCanvas;
    const sourceWidth = Math.max(0, Number(sourceCanvas?.width) || 0);
    const sourceHeight = Math.max(0, Number(sourceCanvas?.height) || 0);
    if (sourceWidth <= 0 || sourceHeight <= 0) {
      return false;
    }

    let snapshotCanvas;
    try {
      snapshotCanvas = createDomCanvas(sourceWidth, sourceHeight);
    } catch {
      return false;
    }

    const context = snapshotCanvas.getContext?.('2d');
    if (!context || typeof context.drawImage !== 'function') {
      return false;
    }

    try {
      context.drawImage(sourceCanvas, 0, 0);
    } catch {
      try {
        context.drawImage(backingCanvas, 0, 0);
      } catch {
        return false;
      }
    }

    this.#resizeSnapshot = {
      canvas: snapshotCanvas,
      width: sourceWidth,
      height: sourceHeight,
    };
    return true;
  }

  #clearResizeSnapshot() {
    this.#resizeSnapshot = null;
  }

  #presentSurface(options = {}) {
    if (!this.#surfaceBinding || this.#surfaceBinding.type !== 'offscreen-canvas') {
      return;
    }

    const { backingCanvas, targetCanvas } = this.#surfaceBinding;
    const snapshot = options.useResizeSnapshot ? this.#resizeSnapshot : null;
    const sourceCanvas = snapshot?.canvas || backingCanvas;
    const sourceWidth = Math.max(0, Number(snapshot?.width ?? sourceCanvas.width) || 0);
    const sourceHeight = Math.max(0, Number(snapshot?.height ?? sourceCanvas.height) || 0);
    const targetWidth = Math.max(0, Number(targetCanvas.width) || 0);
    const targetHeight = Math.max(0, Number(targetCanvas.height) || 0);
    const drawWidth = Math.min(sourceWidth, targetWidth);
    const drawHeight = Math.min(sourceHeight, targetHeight);
    const context = targetCanvas.getContext('2d');
    if (
      !context ||
      typeof context.clearRect !== 'function' ||
      typeof context.drawImage !== 'function'
    ) {
      return;
    }

    if (typeof context.save === 'function') {
      context.save();
    }
    if (typeof context.setTransform === 'function') {
      context.setTransform(1, 0, 0, 1, 0, 0);
    } else if (typeof context.resetTransform === 'function') {
      context.resetTransform();
    }
    context.clearRect(0, 0, targetWidth, targetHeight);
    if (drawWidth > 0 && drawHeight > 0) {
      context.drawImage(sourceCanvas, 0, 0, drawWidth, drawHeight, 0, 0, drawWidth, drawHeight);
    }
    if (typeof context.restore === 'function') {
      context.restore();
    }
  }

  #resetCloseRequestedState() {
    this.#closeRequested = false;
  }

  #consumeCloseRequested() {
    if (this.#destroyed || this.#closeRequested) {
      return false;
    }
    if (typeof this.#rawView.consumeCloseRequested !== 'function') {
      return false;
    }
    if (!this.#rawView.consumeCloseRequested()) {
      return false;
    }

    const source =
      typeof this.#rawView.currentCloseRequestSource === 'function'
        ? this.#rawView.currentCloseRequestSource()
        : '';
    const context = { source };
    let allow = true;
    if (typeof this.#onCloseRequested === 'function') {
      try {
        const result = this.#onCloseRequested(context);
        if (typeof result !== 'boolean') {
          console.warn(
            'InkView onCloseRequested returned a non-boolean value; treating it as allow=true.',
            result,
          );
        } else {
          allow = result;
        }
      } catch (error) {
        allow = false;
        console.error('InkView onCloseRequested failed; denying close request.', error);
      }
    }
    if (typeof this.#rawView.resolveCloseRequested === 'function') {
      this.#rawView.resolveCloseRequested(allow);
    }
    if (allow) {
      this.#consumeClosed();
    }
    return false;
  }

  #consumeClosed() {
    if (this.#destroyed || this.#closeRequested) {
      return this.#closeRequested;
    }
    if (typeof this.#rawView.consumeClosed !== 'function') {
      return false;
    }
    if (!this.#rawView.consumeClosed()) {
      return false;
    }

    const source =
      typeof this.#rawView.currentClosedSource === 'function'
        ? this.#rawView.currentClosedSource()
        : '';
    this.flushTelemetry();
    this.#closeRequested = true;
    this.#hostCapabilityController?.release();
    this.stopRendering();
    if (typeof this.#onClosed === 'function') {
      this.#onClosed({ source });
    }
    return true;
  }

  #bindHostCapabilityEvents() {
    for (const eventType of HOST_CAPABILITY_EVENT_TYPES) {
      this.#hostCapabilitiesTarget.addEventListener(eventType, (event) => {
        if (this.#destroyed || typeof this.#rawView.dispatchHostCapabilityEvent !== 'function') {
          return;
        }
        if (
          eventType === 'maps.sessionchange' &&
          !this.#hostCapabilityController?.acceptMapsEvent(event?.detail)
        )
          return;
        const buildIpcEvent = HOST_CAPABILITY_EVENT_BUILDERS[eventType];
        if (typeof buildIpcEvent !== 'function') {
          return;
        }
        try {
          const ipcEvent = buildIpcEvent(event?.detail);
          this.#rawView.dispatchHostCapabilityEvent(JSON.stringify(ipcEvent));
          this.requestRender();
        } catch (error) {
          console.error(`InkView failed to bridge host capability event \`${eventType}\`.`, error);
        }
      });
    }
  }

  attachSurface(surface) {
    const normalizedSurface = normalizeSurfaceDescriptor(surface);
    if (!normalizedSurface) {
      throw new TypeError('`surface` must be provided.');
    }
    this.#clearResizeSnapshot();

    if (normalizedSurface.type === 'html-canvas') {
      this.#rawView.bindCanvas(normalizedSurface.canvas);
      this.#surfaceBinding = {
        type: 'html-canvas',
        canvas: normalizedSurface.canvas,
      };
      this.#surface = normalizedSurface;
      this.#canvas = normalizedSurface.canvas;
      this.#syncRawViewSize();
      if (this.#layoutMode === 'width-constrained-auto-height') {
        this.#syncHtmlCanvasAutoHeight(this.#latestContentSize || { height: this.#logicalHeight });
      }
      return this;
    }

    const backingCanvas = createDomCanvas(this.#physicalWidth(), this.#physicalHeight());
    this.#rawView.bindCanvas(backingCanvas);
    this.#surfaceBinding = {
      type: 'offscreen-canvas',
      backingCanvas,
      targetCanvas: normalizedSurface.canvas,
    };
    this.#surface = normalizedSurface;
    this.#canvas = backingCanvas;
    this.#syncRawViewSize();
    this.#syncSurfaceBindingSize(this.#logicalWidth, this.#logicalHeight);
    this.#presentSurface();
    return this;
  }

  detachSurface(options = {}) {
    if (!this.#surface && !this.#canvas) {
      return this;
    }
    this.#clearResizeSnapshot();

    if (options.clear !== false) {
      this.#clearSurfaceContents();
    }
    if (typeof this.#rawView.clearSurface === 'function') {
      this.#rawView.clearSurface();
    }
    if (typeof this.#rawView.setHostCapabilities === 'function') {
      this.#rawView.setHostCapabilities(null);
    }
    this.#surfaceBinding = null;
    this.#surface = null;
    this.#canvas = null;
    return this;
  }

  getSurface() {
    return cloneSurfaceDescriptor(this.#surface);
  }

  bindCanvas(canvas) {
    return this.attachSurface({ type: 'html-canvas', canvas });
  }

  bindDomEvents(options = {}) {
    const canvas = options.canvas || this.#canvas;
    if (!canvas) {
      throw new Error('bindDomEvents requires a bound canvas.');
    }

    if (this.#domCleanup) {
      this.#domCleanup();
    }

    const keyboardTarget = options.keyboardTarget || globalThis.window || canvas;
    const focusTarget = options.focusTarget || canvas;
    const syncFocus = options.syncFocus === true;
    const listeners = [];
    const addListener = (target, type, listener, listenerOptions) => {
      if (!target || typeof target.addEventListener !== 'function') {
        return;
      }
      target.addEventListener(type, listener, listenerOptions);
      listeners.push(() => target.removeEventListener(type, listener, listenerOptions));
    };

    if (
      syncFocus &&
      focusTarget &&
      typeof focusTarget.setAttribute === 'function' &&
      focusTarget.tabIndex < 0
    ) {
      focusTarget.setAttribute('tabindex', '0');
    }

    const scaleWheelDelta = (event) => {
      const rect = canvas.getBoundingClientRect();
      const scaleX = rect.width > 0 ? canvas.width / rect.width : this.#scaleFactor;
      const scaleY = rect.height > 0 ? canvas.height / rect.height : this.#scaleFactor;
      // DOM wheel deltas describe scrolling; Ink expects content movement.
      return {
        deltaX: -(event.deltaX || 0) * scaleX,
        deltaY: -(event.deltaY || 0) * scaleY,
      };
    };

    addListener(canvas, 'pointerdown', (event) => {
      if (!this.isInputEnabled()) {
        return;
      }
      const { x, y } = getPointerPosition(canvas, event);
      this.notifyUserInteraction();
      if (syncFocus && focusTarget && typeof focusTarget.focus === 'function') {
        focusTarget.focus();
      }
      this.#rawView.dispatchPointer(
        'pointerdown',
        x,
        y,
        event.pointerId || 0,
        event.button || 0,
        0,
        0,
      );
      this.requestRender();
    });
    addListener(canvas, 'pointermove', (event) => {
      if (!this.isInputEnabled()) {
        return;
      }
      const { x, y } = getPointerPosition(canvas, event);
      this.#rawView.dispatchPointer(
        'pointermove',
        x,
        y,
        event.pointerId || 0,
        event.button || 0,
        0,
        0,
      );
      this.requestRender();
    });
    addListener(canvas, 'pointerup', (event) => {
      if (!this.isInputEnabled()) {
        return;
      }
      const { x, y } = getPointerPosition(canvas, event);
      this.#rawView.dispatchPointer(
        'pointerup',
        x,
        y,
        event.pointerId || 0,
        event.button || 0,
        0,
        0,
      );
      this.requestRender();
    });
    addListener(canvas, 'pointercancel', (event) => {
      if (!this.isInputEnabled()) {
        return;
      }
      const { x, y } = getPointerPosition(canvas, event);
      this.#rawView.dispatchPointer(
        'touchcancel',
        x,
        y,
        event.pointerId || 0,
        event.button || 0,
        0,
        0,
      );
      this.requestRender();
    });
    addListener(
      canvas,
      'wheel',
      (event) => {
        if (!this.isInputEnabled()) {
          return;
        }
        const { x, y } = getPointerPosition(canvas, event);
        const { deltaX, deltaY } = scaleWheelDelta(event);
        if (options.preventWheelDefault !== false && typeof event.preventDefault === 'function') {
          event.preventDefault();
        }
        this.#rawView.dispatchPointer('mousewheel', x, y, 0, 0, deltaX, deltaY);
        this.requestRender();
      },
      { passive: false },
    );

    addListener(keyboardTarget, 'keydown', (event) => {
      this.#rawView.dispatchInput(
        'keydown',
        normalizeKeyboardCode(event),
        Number(event.timeStamp || Date.now()),
      );
      this.requestRender();
    });
    addListener(keyboardTarget, 'keyup', (event) => {
      this.#rawView.dispatchInput(
        'keyup',
        normalizeKeyboardCode(event),
        Number(event.timeStamp || Date.now()),
      );
      this.requestRender();
    });
    if (syncFocus) {
      addListener(focusTarget, 'focus', () => {
        this.focus();
      });
      addListener(focusTarget, 'blur', () => {
        this.blur();
      });
    }

    this.#domCleanup = () => {
      for (const dispose of listeners.splice(0)) {
        dispose();
      }
      this.#domCleanup = null;
    };

    return this.#domCleanup;
  }

  /** Accepts Source containing a project, named template updates, or both. */
  openSource({ source, sourceName = null, appId }, query = null, hostOptions = null) {
    if (typeof appId !== 'string' || !appId.trim()) {
      throw new TypeError('`appId` must be a non-empty string.');
    }
    if (typeof source !== 'string') throw new TypeError('`source` must be a string.');
    const stream = new InkHostStream(
      this.#rawView,
      'source',
      {
        appId,
        sourceName,
        query: serializeQuery(query),
        hostOptions: this.#openHostOptions(hostOptions),
      },
      () => this.#destroyed,
    );
    try {
      stream.send('open', source);
      this.#resetCloseRequestedState();
    } finally {
      // Dispatch can commit valid updates before reporting a later failure.
      this.#requestSourceRender();
    }
    return this;
  }

  /** Streams Source; initialization activates once before its updates or at EOF. */
  startSourceStream({ appId, sourceName = null }, query = null, hostOptions = null) {
    if (typeof appId !== 'string' || !appId.trim()) {
      throw new TypeError('`appId` must be a non-empty string.');
    }
    return this.#sourceWriter({
      appId,
      sourceName,
      query: serializeQuery(query),
      hostOptions: this.#openHostOptions(hostOptions),
    });
  }

  #sourceWriter(options) {
    const stream = new InkHostStream(this.#rawView, 'source', options, () => this.#destroyed);
    let state = 'open';
    const send = (action, chunk = null) => {
      try {
        stream.send(action, chunk);
      } finally {
        this.#requestSourceRender();
      }
    };
    send('open');
    this.#resetCloseRequestedState();
    const writer = Object.freeze({
      write: (chunk) => {
        if (state !== 'open') throw new Error('Source stream is closed.');
        if (typeof chunk !== 'string') throw new TypeError('Source chunks must be strings.');
        send('write', chunk);
        return writer;
      },
      finish: () => {
        if (state !== 'open') throw new Error('Source stream is closed.');
        state = 'failed';
        send('close');
        state = 'closed';
        return this;
      },
      abort: () => {
        if (state === 'closed') throw new Error('Source stream is closed.');
        send('abort');
        if (this.#rawView.isRunning?.() === false) this.#clearSurfaceContents();
        state = 'closed';
        return this;
      },
    });
    return writer;
  }

  #requestSourceRender() {
    // Failed dispatch can activate a replacement in a previously closed view.
    if (this.#closeRequested && !this.#destroyed && this.#rawView.isRunning?.()) {
      this.#resetCloseRequestedState();
    }
    this.requestRender();
  }

  openBundle({ appId, files, initialPage = null, query = null, hostOptions = null }) {
    if (typeof appId !== 'string' || !appId.trim()) {
      throw new Error('`appId` must be a non-empty string.');
    }

    this.#resetCloseRequestedState();
    this.#rawView.openBundle(
      appId,
      normalizeBundleFiles(files),
      initialPage,
      serializeQuery(query),
      this.#openHostOptions(hostOptions),
    );
    this.#consumeCloseRequested();
    if (!this.#consumeClosed()) {
      this.requestRender();
    }
    return this;
  }

  open(path, initialPage = null, query = null, hostOptions = null) {
    if (typeof path !== 'string' || !path.trim()) {
      throw new Error('`path` must be a non-empty string.');
    }

    this.#resetCloseRequestedState();
    this.#rawView.open(
      path.trim(),
      initialPage,
      serializeQuery(query),
      this.#openHostOptions(hostOptions),
    );
    this.#consumeCloseRequested();
    if (!this.#consumeClosed()) {
      this.requestRender();
    }
    return this;
  }

  async openFromVfs({
    appId,
    baseUrl,
    initialPage = null,
    query = null,
    fetch,
    signal,
    headers,
    requestInterceptor,
    hostOptions = null,
  }) {
    const bundle = await loadBundleFromVfs({
      appId,
      baseUrl,
      fetch,
      signal,
      headers,
      requestInterceptor,
    });
    this.openBundle({
      appId: bundle.appId,
      files: bundle.files,
      initialPage,
      query,
      hostOptions,
    });
    return bundle;
  }

  setViewport(width, height, scaleFactorOrOptions = getDefaultScaleFactor()) {
    const hasResizeOptions = isResizeOptions(scaleFactorOrOptions);
    const shouldResetScroll = hasResizeOptions && scaleFactorOrOptions.resetScroll === true;
    const nextLayoutMode = hasResizeOptions
      ? scaleFactorOrOptions.layoutMode == null
        ? this.#layoutMode
        : normalizeLayoutMode(scaleFactorOrOptions.layoutMode)
      : this.#layoutMode;
    const nextScaleFactor = hasResizeOptions
      ? Object.prototype.hasOwnProperty.call(scaleFactorOrOptions, 'scaleFactor')
        ? normalizeScaleFactor(scaleFactorOrOptions.scaleFactor)
        : this.#scaleFactor
      : normalizeScaleFactor(scaleFactorOrOptions);
    const nextWidth = Math.max(1, Number(width) || 1);
    const fallbackHeight =
      nextLayoutMode === 'width-constrained-auto-height'
        ? this.#logicalHeight
        : this.#boundedHeight;
    const nextHeight = Math.max(1, Number(height) || fallbackHeight || 1);
    const layoutModeChanged = nextLayoutMode !== this.#layoutMode;

    this.#logicalWidth = nextWidth;
    this.#logicalHeight = nextHeight;
    this.#scaleFactor = nextScaleFactor;
    if (nextLayoutMode === 'bounded') {
      this.#boundedHeight = nextHeight;
    }

    if (layoutModeChanged) {
      this.#layoutMode = nextLayoutMode;
      this.#latestContentSize = null;
      this.#pendingAutoHeightContentSize = null;
      this.#clearResizeSnapshot();
      if (typeof this.#rawView.setLayoutMode === 'function') {
        this.#rawView.setLayoutMode(nextLayoutMode);
      }
    }

    this.#syncRawViewSize(this.#logicalWidth, this.#logicalHeight, shouldResetScroll);
    this.#syncSurfaceForCurrentLayoutMode();
    this.#presentSurface({ useResizeSnapshot: true });
    this.requestRender();
    return this;
  }

  resize(width, height, scaleFactorOrOptions = getDefaultScaleFactor()) {
    return this.setViewport(width, height, scaleFactorOrOptions);
  }

  setLayoutMode(layoutMode) {
    const nextLayoutMode = normalizeLayoutMode(layoutMode);
    if (this.#layoutMode === nextLayoutMode) {
      return this;
    }

    const currentContentSize = this.#currentContentSize();
    this.#layoutMode = nextLayoutMode;
    this.#latestContentSize = currentContentSize;
    this.#rawView.setLayoutMode(nextLayoutMode);

    if (nextLayoutMode === 'bounded') {
      this.#logicalHeight = this.#boundedHeight;
      this.#syncRawViewSize();
      this.#syncBoundSurfaceSize();
    } else if (currentContentSize) {
      this.#syncHtmlCanvasAutoHeight(currentContentSize);
    } else {
      this.#syncRawViewSize();
      this.#syncAutoHeightSurfaceSize();
    }

    this.requestRender();
    return this;
  }

  focus() {
    this.#rawView.focus();
    this.requestRender();
    return this;
  }

  blur() {
    this.#rawView.blur();
    this.requestRender();
    return this;
  }

  setTarget(target) {
    this.#rawView.setTarget(normalizeHostTarget(target));
    this.requestRender();
    return this;
  }

  setInteractive(interactive) {
    const value = Boolean(interactive);
    if (typeof this.#rawView.updateViewContext === 'function') {
      this.#rawView.updateViewContext('', '', value ? 1 : 0);
    } else {
      this.#rawView.setInteractive(value);
    }
    this.requestRender();
    return this;
  }

  isInteractive() {
    return Boolean(this.#rawView.isInteractive());
  }

  updateViewContext(update) {
    const normalized = normalizeViewContextUpdate(update);
    if (typeof this.#rawView.updateViewContext !== 'function') {
      const updatedFieldCount = [
        normalized.focus,
        normalized.target,
        normalized.inputEnabled,
      ].filter((value) => value != null).length;
      if (updatedFieldCount > 1) {
        throw new Error('Atomic multi-field updates require raw `updateViewContext` support.');
      }
      if (normalized.focus === 'focus') this.#rawView.focus();
      if (normalized.focus === 'blur') this.#rawView.blur();
      if (normalized.target != null) this.#rawView.setTarget(normalized.target);
      if (normalized.inputEnabled != null) {
        this.#rawView.setInteractive(normalized.inputEnabled);
      }
    } else {
      const encode = (value) => (value == null ? -1 : value ? 1 : 0);
      this.#rawView.updateViewContext(
        normalized.focus || '',
        normalized.target || '',
        encode(normalized.inputEnabled),
      );
    }
    this.requestRender();
    return this;
  }

  setInputEnabled(enabled) {
    return this.updateViewContext({ inputEnabled: Boolean(enabled) });
  }

  isInputEnabled() {
    return typeof this.#rawView.isInputEnabled === 'function'
      ? Boolean(this.#rawView.isInputEnabled())
      : Boolean(this.#rawView.isInteractive());
  }

  notifyUserInteraction() {
    this.#rawView.notifyUserInteraction();
    return this;
  }

  async setHostProvider(provider) {
    this.#hostProviderBinding?.dispose();
    this.#hostProviderBinding = null;
    if (!provider) return this;
    if (this.#destroyed) throw new DOMException('View is destroyed', 'InvalidStateError');
    if (typeof provider.connect !== 'function' || typeof provider.request !== 'function')
      throw new TypeError('Host provider requires connect and request callbacks');
    if (typeof this.#rawView.bindHostProvider !== 'function')
      throw new DOMException('WASM host provider support is unavailable', 'NotSupportedError');
    const binding = new HostProviderBinding(this.#rawView, provider, () => this.requestRender());
    this.#hostProviderBinding = binding;
    await binding.connect();
    return this;
  }

  setHostCapabilities(capabilities) {
    ensureHostCapabilitiesObject(capabilities);
    const previousMaps = this.#hostCapabilityController?.mapsHost;
    const cleanup =
      this.#hostCapabilityController?.dispose(capabilities?.maps) || this.#hostCapabilityCleanup;
    this.#hostCapabilityCleanup = cleanup;
    const normalizedCapabilities = normalizeHostCapabilities(
      capabilities,
      this.#hostCapabilitiesTarget,
      cleanup,
      previousMaps,
      (targetId, sessionId) => {
        if (this.#destroyed || typeof this.#rawView.dispatchHostCapabilityEvent !== 'function')
          return;
        try {
          this.#rawView.dispatchHostCapabilityEvent(
            JSON.stringify(
              createIpcEvent('maps.sessioninterrupted', targetId, {
                type: 'Maps',
                data: { type: 'Interrupted', data: { sessionId } },
              }),
            ),
          );
          this.requestRender();
        } catch (error) {
          console.error('InkView failed to interrupt the replaced Maps host.', error);
        }
      },
    );
    this.#hostCapabilityController = normalizedCapabilities;
    if (typeof this.#rawView.setHostCapabilities === 'function') {
      this.#rawView.setHostCapabilities(normalizedCapabilities);
    }
    return this;
  }

  getHostCapabilitiesTarget() {
    return this.#hostCapabilitiesTarget;
  }

  get hostCapabilitiesTarget() {
    return this.#hostCapabilitiesTarget;
  }

  dispatchPointer(eventType, x, y, id = 0, button = 0, deltaX = 0, deltaY = 0) {
    this.#rawView.dispatchPointer(eventType, x, y, id, button, deltaX, deltaY);
    this.requestRender();
    return this;
  }

  dispatchInput(eventType, code, timestamp = Date.now()) {
    this.#rawView.dispatchInput(eventType, code, Number(timestamp));
    this.requestRender();
    return this;
  }

  dispatchVoiceWakeup(keyword, timestamp = Date.now()) {
    if (typeof keyword !== 'string' || !keyword.trim()) {
      throw new TypeError('`keyword` must be a non-empty string.');
    }
    const handled = this.#rawView.dispatchVoiceWakeup(keyword, Number(timestamp));
    this.requestRender();
    return handled !== false;
  }

  dispatchConnectivityEvent(status) {
    this.#rawView.dispatchConnectivityEvent(normalizeConnectivityStatus(status));
    this.requestRender();
    return this;
  }

  dispatchConnectivityState(state) {
    if (state == null || typeof state !== 'object' || Array.isArray(state)) {
      throw new TypeError('`state` must be an object.');
    }
    if (typeof this.#rawView.dispatchConnectivityState === 'function') {
      this.#rawView.dispatchConnectivityState({ ...state });
    } else {
      this.#rawView.dispatchConnectivityEvent(state.online ? 'online' : 'offline');
    }
    this.requestRender();
    return this;
  }

  dispatchMessageEvent(dataOrJson, origin = 'host', lastEventId = '', format = 'auto') {
    const metadata = normalizeHostMessageMetadata(origin, lastEventId);
    const payload = serializeHostMessagePayload(dataOrJson, format);
    this.#rawView.dispatchMessageEvent(
      payload.payloadText,
      metadata.origin,
      metadata.lastEventId,
      payload.format,
    );
    this.requestRender();
    return this;
  }

  createMessageStream(origin = 'host', lastEventId = '') {
    const metadata = normalizeHostMessageMetadata(origin, lastEventId);
    return new InkHostMessageStream(
      new InkHostStream(this.#rawView, 'message', metadata, () => this.#destroyed),
      () => this.requestRender(),
    );
  }

  render() {
    if (this.#destroyed || this.#closeRequested) {
      return false;
    }
    if (this.#rendering) {
      this.requestRender();
      return false;
    }

    this.#rendering = true;
    try {
      const appliedAutoHeight = this.#applyPendingAutoHeightContentSize();
      const hasMoreWork = Boolean(this.#rawView.render());
      const contentSizeChanged = this.#consumeContentSizeChanged();
      this.#consumeMessageEvent();
      this.#consumePerformanceEntry();
      this.#consumeWindowOpenRequests();
      if (hasMoreWork) {
        this.#clearResizeSnapshot();
        this.#presentSurface();
      } else if (appliedAutoHeight) {
        this.#presentSurface({ useResizeSnapshot: true });
      }
      this.#consumeCloseRequested();
      const closeRequested = this.#consumeClosed();
      if (
        !closeRequested &&
        (hasMoreWork || contentSizeChanged || appliedAutoHeight || this.#autoRender)
      ) {
        this.requestRender();
      }
      return !closeRequested && hasMoreWork;
    } finally {
      this.#rendering = false;
    }
  }

  requestRender() {
    if (this.#destroyed || this.#closeRequested) {
      return this;
    }
    if (this.#frameHandle != null) {
      return this;
    }

    this.#frameHandle = this.#animationFrameApi.request(() => {
      this.#frameHandle = null;
      this.render();
    });
    return this;
  }

  startRendering() {
    if (this.#closeRequested) {
      return this;
    }
    this.#autoRender = true;
    this.requestRender();
    return this;
  }

  stopRendering() {
    if (this.#telemetryProvider) this.#rawView.suspendTelemetryFrames?.();
    this.#autoRender = false;
    if (this.#frameHandle != null) {
      this.#animationFrameApi.cancel(this.#frameHandle);
      this.#frameHandle = null;
    }
    return this;
  }

  isRunning() {
    return !this.#closeRequested && Boolean(this.#rawView.isRunning());
  }

  isDestroyed() {
    return this.#destroyed;
  }

  isRendering() {
    return this.#autoRender;
  }

  setOnCloseRequested(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onCloseRequested = callback || null;
    return this;
  }

  get onCloseRequested() {
    return this.#onCloseRequested;
  }

  set onCloseRequested(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onCloseRequested = callback || null;
  }

  setOnClosed(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onClosed = callback || null;
    return this;
  }

  get onClosed() {
    return this.#onClosed;
  }

  set onClosed(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onClosed = callback || null;
  }

  setOnContentSizeChanged(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onContentSizeChanged = callback || null;
    return this;
  }

  get onContentSizeChanged() {
    return this.#onContentSizeChanged;
  }

  set onContentSizeChanged(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onContentSizeChanged = callback || null;
  }

  setOnMessage(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onMessage = callback || null;
    return this;
  }

  get onMessage() {
    return this.#onMessage;
  }

  set onMessage(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onMessage = callback || null;
  }

  setOnPerformanceEntry(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onPerformanceEntry = callback || null;
    return this;
  }

  get onPerformanceEntry() {
    return this.#onPerformanceEntry;
  }

  set onPerformanceEntry(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onPerformanceEntry = callback || null;
  }

  setOnOpenRequested(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.onOpenRequested = callback || null;
    return this;
  }

  get onOpenRequested() {
    return this.#onOpenRequested;
  }

  set onOpenRequested(callback) {
    if (callback != null && typeof callback !== 'function') {
      throw new TypeError('`callback` must be a function or null.');
    }
    this.#onOpenRequested = callback || null;
  }

  isCloseRequested() {
    return this.#closeRequested;
  }

  destroy() {
    this.#appModelContext?.dispose();
    if (this.#destroyed) {
      return;
    }
    this.flushTelemetry();
    this.setTelemetryProvider(null);
    this.#destroyed = true;
    this.#hostProviderBinding?.dispose();
    this.#hostProviderBinding = null;
    this.#hostCapabilityController?.dispose();
    this.stopRendering();
    if (this.#clearOnDestroy) {
      this.#clearSurfaceContents();
    }
    if (this.#domCleanup) {
      this.#domCleanup();
    }
    if (typeof this.#rawView.clearSurface === 'function') {
      this.#rawView.clearSurface();
    }
    this.#surfaceBinding = null;
    this.#surface = null;
    this.#canvas = null;
    this.#rawView.destroy();
  }
}

export function createInkView(options) {
  return InkView.create(options);
}

/**
 * Renders one widget entry through its optional `onPreview()` lifecycle and
 * returns a detached ImageBitmap containing the final frame.
 */
export async function renderPreviewToImageBitmap(files, options = {}) {
  const entry = typeof options.entry === 'string' ? options.entry.trim() : '';
  if (!entry) {
    throw new TypeError('`entry` must be a non-empty widget path.');
  }

  const width = Math.trunc(Number(options.width ?? 480));
  const height = Math.trunc(Number(options.height ?? 140));
  if (!Number.isFinite(width) || width <= 0) {
    throw new TypeError('`width` must be a positive integer.');
  }
  if (!Number.isFinite(height) || height <= 0) {
    throw new TypeError('`height` must be a positive integer.');
  }
  if (typeof globalThis.OffscreenCanvas !== 'function') {
    throw new Error('renderPreviewToImageBitmap requires OffscreenCanvas support.');
  }

  const signal = options.signal;
  signal?.throwIfAborted();
  const bindings = await initInk();
  signal?.throwIfAborted();

  const targetCanvas = new globalThis.OffscreenCanvas(width, height);
  const backingCanvas = createDomCanvas(width, height);
  const rawView = instantiateInkWebView(bindings, { width, height });

  try {
    rawView.bindCanvas(backingCanvas);
    previewAppSequence += 1;
    rawView.openPreviewBundle(
      `ink-preview-${Date.now()}-${previewAppSequence}`,
      normalizeBundleFiles(files),
      entry,
      serializeQuery(options.query ?? null),
    );

    const animationFrame = ensureAnimationFrameApi();
    while (!rawView.pollPreview()) {
      signal?.throwIfAborted();
      await new Promise((resolve, reject) => {
        let handle = null;
        const abort = () => {
          animationFrame.cancel(handle);
          reject(signal.reason);
        };
        handle = animationFrame.request(() => {
          signal?.removeEventListener('abort', abort);
          resolve();
        });
        signal?.addEventListener('abort', abort, { once: true });
        if (signal?.aborted) {
          abort();
        }
      });
    }

    signal?.throwIfAborted();
    rawView.render();
    const context = targetCanvas.getContext('2d');
    if (!context || typeof context.drawImage !== 'function') {
      throw new Error('Failed to create the offscreen preview rendering context.');
    }
    context.drawImage(backingCanvas, 0, 0, width, height);

    if (typeof targetCanvas.transferToImageBitmap === 'function') {
      return targetCanvas.transferToImageBitmap();
    }
    if (typeof globalThis.createImageBitmap === 'function') {
      return globalThis.createImageBitmap(targetCanvas);
    }
    throw new Error('renderPreviewToImageBitmap requires ImageBitmap support.');
  } finally {
    rawView.destroy();
  }
}

export function createFrameworkBindings() {
  return {
    ensureLeadingSlash,
    initInk,
    createInkView,
    configureNetwork,
    setInkRequestInterceptor,
    clearInkRequestInterceptor,
    createProxyUrlResolver,
  };
}

/** Explicit worker session. All operation code executes inside Ink QuickJS/WASM. */
export class InkWorkerHost {
  #telemetryDelivery = null;
  #raw;
  #calls = new Map();
  #timer = null;
  #closed = false;
  #services;
  #serviceCalls = new Map();
  #resources = new Map();
  #deliveryEvents = [];
  #deliveryIndex = 0;
  static async create(options) {
    validateTelemetryProvider(options.telemetryProvider);
    await initInk(options.wasm || {});
    const services = new Map(Object.entries(options.services || {}));
    for (const handler of services.values())
      if (typeof handler !== 'function')
        throw new TypeError('Worker service handlers must be functions');
    let raw;
    try {
      raw = new RawInkWebWorkerHost(
        normalizeBundleFiles(options.files),
        options.worker,
        serializeHostJson(options.configuration || {}),
        JSON.stringify([...services.keys()]),
        options.telemetryProvider && options.telemetry ? JSON.stringify(options.telemetry) : null,
      );
    } catch (error) {
      try {
        const batch = JSON.parse(error)?.telemetryBatch;
        if (batch && options.telemetryProvider)
          Promise.resolve(options.telemetryProvider.onBatch(batch)).catch(() => {});
      } catch (_) {
        /* Preserve the original Worker startup error. */
      }
      throw error;
    }
    return new InkWorkerHost(raw, services, options.telemetryProvider);
  }
  constructor(raw, services = new Map(), telemetryProvider = null) {
    this.#raw = raw;
    this.#services = services;
    if (telemetryProvider) this.#telemetryDelivery = new TelemetryDelivery(raw, telemetryProvider);
  }
  flushTelemetry() {
    this.#telemetryDelivery?.flush();
    return this;
  }
  getTelemetryDiagnostics() {
    return this.#closed ? {} : JSON.parse(this.#raw.telemetryDiagnosticsJson?.() || '{}');
  }
  invoke(operation, input, options = {}) {
    return this.#invoke(operation, input, options, null);
  }
  invokeStream(operation, input, options = {}) {
    const host = this;
    const state = {
      id: null,
      previous: null,
      queued: null,
      waiter: null,
      done: false,
      error: null,
      returned: false,
    };
    state.finish = (error) => {
      state.done = true;
      state.error = error;
      if (error) state.queued = null;
      if (state.waiter) {
        const waiter = state.waiter;
        state.waiter = null;
        error ? waiter.reject(error) : waiter.resolve({ done: true });
      }
    };
    state.push = (chunk) => {
      if (state.done) return;
      const data =
        chunk.data.kind === 'bytes'
          ? {
              kind: 'bytes',
              value: Uint8Array.from(atob(chunk.data.value), (value) => value.charCodeAt(0)),
            }
          : chunk.data;
      const value = { data, sequence: chunk.sequence };
      if (state.waiter) {
        const waiter = state.waiter;
        state.waiter = null;
        state.previous = value.sequence;
        waiter.resolve({ done: false, value: data });
      } else state.queued = value;
    };
    const result = this.#invoke(operation, input, options, state);
    result.catch((error) => state.finish(error)); // Iterator-only consumers do not cause an unhandled rejection.
    const iterator = {
      [Symbol.asyncIterator]() {
        return this;
      },
      next() {
        if (state.returned) return Promise.resolve({ done: true });
        if (state.previous !== null && !host.#closed && state.id) {
          host.#raw.acknowledge_chunk(state.id, state.previous);
          state.previous = null;
          host.#schedule();
        }
        if (state.queued) {
          const chunk = state.queued;
          state.queued = null;
          state.previous = chunk.sequence;
          return Promise.resolve({ done: false, value: chunk.data });
        }
        if (state.error) return Promise.reject(state.error);
        if (state.done) return Promise.resolve({ done: true });
        if (state.waiter)
          return Promise.reject(new TypeError('Only one pending stream read is supported'));
        return new Promise((resolve, reject) => (state.waiter = { resolve, reject }));
      },
      return() {
        state.returned = true;
        state.queued = null;
        state.finish(null);
        if (!host.#closed && state.id) {
          host.#raw.cancel(state.id);
          host.#schedule();
        }
        return Promise.resolve({ done: true });
      },
    };
    return { chunks: iterator, result, cancel: () => iterator.return() };
  }
  #invoke(operation, input, options, stream) {
    return new Promise((resolve, reject) => {
      if (this.#closed) throw new DOMException('Worker host is closed', 'InvalidStateError');
      const { signal, timeoutMs: requestedTimeout, onProgress } = options;
      const timeoutMs = requestedTimeout ?? 30000;
      if (this.#closed) throw new DOMException('Worker host is closed', 'InvalidStateError');
      if (signal !== undefined && !(signal instanceof AbortSignal))
        throw new DOMException('signal must be an AbortSignal', 'DataError');
      if (!Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 120000)
        throw new DOMException('Invalid worker timeout', 'DataError');
      if (signal?.aborted) throw new DOMException('Worker invocation aborted', 'AbortError');
      let id;
      try {
        if (stream && typeof this.#raw.invoke_stream !== 'function')
          throw new DOMException(
            'Runtime does not support invocation streams',
            'NotSupportedError',
          );
        const serializedInput = serializeHostJson(input);
        if (signal?.aborted) throw new DOMException('Worker invocation aborted', 'AbortError');
        if (this.#closed) throw new DOMException('Worker host is closed', 'InvalidStateError');
        id = stream
          ? this.#raw.invoke_stream(operation, serializedInput, timeoutMs)
          : this.#raw.invoke(operation, serializedInput, timeoutMs);
      } catch (failure) {
        reject(hostServiceError(failure));
        return;
      }
      if (stream) stream.id = id;
      const abort = () => {
        if (!this.#closed) {
          this.#raw.cancel(id);
          this.#schedule();
        }
      };
      this.#calls.set(id, {
        resolve,
        reject,
        stream,
        progress: onProgress,
        cleanup: () => signal?.removeEventListener('abort', abort),
      });
      signal?.addEventListener('abort', abort, { once: true });
      this.#schedule();
    });
  }
  #serviceCommand(command) {
    const serialized = serializeHostJson(command);
    if (this.#closed) throw new DOMException('Worker host is closed', 'InvalidStateError');
    const result = JSON.parse(this.#raw.service_command(serialized));
    if (result.Err) throw hostServiceError(result.Err);
    return result.Ok;
  }
  #drainServices(events = JSON.parse(this.#raw.poll_services?.() || '[]')) {
    for (const event of events) {
      if (event.type === 'serviceRequest') {
        if (this.#closed) continue;
        const request = event.request;
        const controller = new AbortController();
        const call = { controller };
        this.#serviceCalls.set(request.id, call);
        const live = () => !this.#closed && this.#serviceCalls.get(request.id) === call;
        const context = Object.freeze({
          requestId: request.id,
          scopeId: request.scope,
          sessionId: request.session,
          signal: controller.signal,
          reportProgress: (value) => {
            if (live()) this.#serviceCommand({ type: 'serviceProgress', id: request.id, value });
          },
          ownResource: (close) => {
            if (typeof close !== 'function')
              throw new TypeError('Resource close must be a function');
            if (!live()) {
              close();
              throw new DOMException('Service call ended', 'InvalidStateError');
            }
            let id;
            try {
              id = this.#serviceCommand({ type: 'serviceResource', id: request.id });
            } catch (error) {
              close();
              throw error;
            }
            this.#resources.set(id, close);
            return id;
          },
        });
        Promise.resolve()
          .then(() => {
            if (!live()) throw new DOMException('Service call cancelled', 'AbortError');
            const handler = this.#services.get(request.name);
            if (!handler) throw new DOMException('Worker service unavailable', 'NotSupportedError');
            return handler(request.arguments, context);
          })
          .then((value) => {
            if (live()) this.#serviceCommand({ type: 'serviceResponse', id: request.id, value });
          })
          .catch((error) => {
            if (live()) {
              const names = [
                'DataError',
                'QuotaExceededError',
                'NotSupportedError',
                'InvalidStateError',
                'NetworkError',
                'AbortError',
                'TimeoutError',
                'OperationError',
              ];
              this.#serviceCommand({
                type: 'serviceResponse',
                id: request.id,
                error: {
                  name: names.includes(error?.name) ? error.name : 'OperationError',
                  message: String(error?.message || 'Host service failed').slice(0, 128),
                },
              });
            }
          })
          .finally(() => {
            if (this.#serviceCalls.get(request.id) === call) this.#serviceCalls.delete(request.id);
            if (!this.#closed) this.#schedule();
          });
      } else if (event.type === 'serviceCancel') {
        const call = this.#serviceCalls.get(event.id);
        this.#serviceCalls.delete(event.id);
        call?.controller.abort();
      } else if (event.type === 'serviceRelease') {
        const close = this.#resources.get(event.id);
        this.#resources.delete(event.id);
        try {
          close?.();
        } catch (_) {
          /* Resource cleanup must continue. */
        }
      }
    }
  }
  #schedule() {
    if (this.#timer !== null || this.#closed) return;
    this.#timer = setTimeout(() => {
      this.#timer = null;
      const events = JSON.parse(this.#raw.poll());
      const chunks = JSON.parse(this.#raw.poll_chunks?.() || '[]');
      const services = JSON.parse(this.#raw.poll_services?.() || '[]');
      // User progress, cancellation and resource callbacks may destroy this host.
      // Read every raw channel first and settle completed calls before service cleanup.
      for (const chunk of chunks) this.#calls.get(chunk.requestId)?.stream?.push(chunk);
      this.#deliver(events);
      this.#drainServices(services);
      if (this.#calls.size || this.#serviceCalls.size) this.#schedule();
    }, 2);
  }
  #deliver(events) {
    this.#deliveryEvents.push(...events);
    // Reentrant destroy() must also settle terminal events already drained by poll().
    while (this.#deliveryIndex < this.#deliveryEvents.length) {
      const event = this.#deliveryEvents[this.#deliveryIndex++];
      const call = this.#calls.get(event.requestId);
      if (!call) continue;
      if (event.type === 'progress') {
        try {
          call.progress?.(event.value);
        } catch (_) {
          /* Observer only. */
        }
      } else {
        this.#calls.delete(event.requestId);
        call.cleanup();
        const error = event.error ? hostServiceError(event.error) : null;
        call.stream?.finish(error);
        error ? call.reject(error) : call.resolve(event.value);
      }
    }
    this.#deliveryEvents = [];
    this.#deliveryIndex = 0;
  }
  destroy() {
    if (this.#closed) return;
    this.#closed = true;
    clearTimeout(this.#timer);
    this.#deliver(JSON.parse(this.#raw.shutdown()));
    // A transport may have drained native terminals before teardown started.
    for (const [requestId] of this.#calls)
      this.#deliver([
        {
          type: 'complete',
          requestId,
          error: { name: 'NetworkError', message: 'Worker host disconnected' },
        },
      ]);
    this.#drainServices();
    for (const call of this.#serviceCalls.values()) call.controller.abort();
    this.#serviceCalls.clear();
    const resources = [...this.#resources.values()];
    this.#resources.clear();
    for (const close of resources) {
      try {
        close();
      } catch (_) {
        /* Close all resources. */
      }
    }
    this.#telemetryDelivery?.flush();
    this.#telemetryDelivery?.close();
    this.#telemetryDelivery = null;
    this.#raw.free?.();
  }
}
export function createInkWorkerHost(options) {
  return InkWorkerHost.create(options);
}
