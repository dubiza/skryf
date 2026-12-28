import {
  OAuthAuthorizationServer,
  OAuthResourceServer,
  insufficientScope,
  type OAuthResourceContext,
  type OAuthResourceTokenValidation,
} from "@cloudflare/workers-oauth-provider";
import type { AuthProps, Env } from "../types";
import { VAULT_SCOPES, hasScope } from "../types";
import { PAT_PREFIX, verifyPersonalAccessToken } from "./pat";

export interface OAuthWiring {
  origin: string;
  mcpResourceUrl: string;
  apiResourceUrl: string;
  authServer: OAuthAuthorizationServer<Env>;
  mcpResource: OAuthResourceServer<Env, AuthProps>;
  apiResource: OAuthResourceServer<Env, AuthProps>;
}

const LOOPBACK_HOSTS = new Set(["localhost", "127.0.0.1", "::1", "[::1]"]);

export function resolveCanonicalOrigin(
  request: Request,
  env: Env,
): { ok: true; origin: string } | { ok: false; status: number; message: string } {
  const reqUrl = new URL(request.url);

  if (env.PUBLIC_URL) {
    let configured: URL;
    try {
      configured = new URL(env.PUBLIC_URL);
    } catch {
      return { ok: false, status: 500, message: "Invalid PUBLIC_URL configuration" };
    }
    const configuredOrigin = configured.origin.toLowerCase();
    if (reqUrl.origin.toLowerCase() !== configuredOrigin) {
      return {
        ok: false,
        status: 421,
        message: `Misdirected request: expected origin ${configuredOrigin}`,
      };
    }
    return { ok: true, origin: configuredOrigin };
  }

  const host = reqUrl.host.toLowerCase();
  const hostname = reqUrl.hostname.toLowerCase();
  const scheme = LOOPBACK_HOSTS.has(hostname) ? reqUrl.protocol : "https:";
  return { ok: true, origin: `${scheme}//${host}` };
}

export type ProtectedDispatchHandler = (
  request: Request,
  env: Env,
  ctx: OAuthResourceContext<AuthProps>,
) => Response | Promise<Response>;

const wiringCache = new Map<string, OAuthWiring>();

export function getOAuthWiring(
  origin: string,
  handlers: {
    onMcp: ProtectedDispatchHandler;
    onApi: ProtectedDispatchHandler;
  },
): OAuthWiring {
  const cached = wiringCache.get(origin);
  if (cached) return cached;

  const mcpResourceUrl = `${origin}/mcp`;
  const apiResourceUrl = `${origin}/api`;

  const authServer = new OAuthAuthorizationServer<Env>({
    issuer: origin,
    resources: [mcpResourceUrl, apiResourceUrl],
    defaultResource: mcpResourceUrl,
    authorizeEndpoint: "/authorize",
    tokenEndpoint: "/oauth/token",
    clientRegistrationEndpoint: "/oauth/register",
    clientIdMetadataDocumentEnabled: true,
    scopesSupported: [...VAULT_SCOPES],
    accessTokenTTL: 3600,
    refreshTokenTTL: 60 * 60 * 24 * 30,
    refreshTokenIdleTTL: 60 * 60 * 24 * 30,
  });

  const validateBearerToken =
    (env: Env) =>
    async (
      resource: string,
      token: string,
    ): Promise<OAuthResourceTokenValidation<AuthProps> | null> => {
      // 1. Check D1-backed Personal Access Tokens (`skryf_pat_...`) for sync CLIs & Wear OS
      if (token.startsWith(PAT_PREFIX)) {
        const pat = await verifyPersonalAccessToken(env.DB, token);
        if (!pat) return null;
        return {
          audience: resource,
          expiresAt: pat.expiresAt,
          scope: pat.scope,
          userId: pat.userId,
          clientId: pat.props.actor,
          props: pat.props,
        };
      }

      // 2. Check OAuth 2.1 access tokens issued by Cloudflare's OAuthAuthorizationServer
      const validated = await authServer.validateToken<Partial<AuthProps>>(resource, token, env);
      if (!validated) return null;

      return {
        audience: validated.audience,
        expiresAt: validated.expiresAt,
        scope: validated.scope,
        userId: validated.userId,
        clientId: validated.clientId,
        props: {
          userId: validated.props.userId ?? validated.userId,
          actor: validated.props.actor ?? `oauth:${validated.userId}`,
          scopes: validated.scope,
          allowedPrefix: validated.props.allowedPrefix ?? null,
        },
      };
    };

  const mcpResource = new OAuthResourceServer<Env, AuthProps>({
    resourceMetadata: {
      resource: mcpResourceUrl,
      authorization_servers: [origin],
      bearer_methods_supported: ["header"],
      resource_name: "Skryf Knowledge Graph MCP",
    },
    requiredScopes: ["vault:read"],
    validateToken: validateBearerToken,
    handler: {
      fetch(request, env, ctx) {
        if (!hasScope(ctx.auth.scope, "vault:read")) {
          return insufficientScope(ctx.auth, ["vault:read"], "Requires vault:read scope");
        }
        return handlers.onMcp(request, env, ctx);
      },
    },
  });

  const apiResource = new OAuthResourceServer<Env, AuthProps>({
    resourceMetadata: {
      resource: apiResourceUrl,
      authorization_servers: [origin],
      bearer_methods_supported: ["header"],
      resource_name: "Skryf Vault Sync & Quick API",
    },
    requiredScopes: ["vault:read"],
    validateToken: validateBearerToken,
    handler: {
      fetch(request, env, ctx) {
        if (!hasScope(ctx.auth.scope, "vault:read")) {
          return insufficientScope(ctx.auth, ["vault:read"], "Requires vault:read scope");
        }
        return handlers.onApi(request, env, ctx);
      },
    },
  });

  const wiring: OAuthWiring = {
    origin,
    mcpResourceUrl,
    apiResourceUrl,
    authServer,
    mcpResource,
    apiResource,
  };
  wiringCache.set(origin, wiring);
  return wiring;
}
