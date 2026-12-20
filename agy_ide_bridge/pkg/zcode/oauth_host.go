package zcode

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	zcodeLegacyEncPrefix   = "enc:v1:"
	zcodeSystemEncPrefix   = "enc:v2:"
	zcodeEnvEncPrefix      = "enc:v2:env:"
	defaultZaiAPIBase      = "https://api.z.ai"
	defaultBigModelAPIBase = "https://bigmodel.cn"
	defaultZCodePlanOrigin = "https://zcode.z.ai"
	defaultZCodeAppVersion = "4.2.0"
	codingPlanUsageScene   = 1
	projectTokenClientVer  = "0.18.4"
	defaultOrgNameCN       = "默认机构"
	defaultProjectNameCN   = "默认项目"
	projectTokenTimeout    = 20 * time.Second
	projectTokenRefreshGap = 120 * time.Second
)

type cachedProjectToken struct {
	token          string
	fingerprint    string
	apiKeyId       string
	organizationId string
	projectId      string
	accountScope   string
	expiresAt      time.Time
}

type builtinAccountProviderRule struct {
	ProviderID  string
	AccountType string // "zai" | "bigmodel"
	Mode        string // "individual-coding-plan", etc.
	ModelIDs    []string
}

type oauthHeaderCache struct {
	mu     sync.Mutex
	tokens map[string]*cachedProjectToken
	client *http.Client
}

func (m *Manager) oauthState() *oauthHeaderCache {
	m.oauthMu.Lock()
	defer m.oauthMu.Unlock()
	if m.oauthCache == nil {
		m.oauthCache = &oauthHeaderCache{
			tokens: make(map[string]*cachedProjectToken),
			client: &http.Client{Timeout: projectTokenTimeout},
		}
	}
	return m.oauthCache
}

func (m *Manager) clearOAuthTokenCache() {
	c := m.oauthState()
	c.mu.Lock()
	c.tokens = make(map[string]*cachedProjectToken)
	c.mu.Unlock()
}

func zcodeSecretKey(secret string) []byte {
	sum := sha256.Sum256([]byte(secret))
	return sum[:]
}

func zcodeKeyFingerprint(key []byte) string {
	sum := sha256.Sum256(key)
	return hex.EncodeToString(sum[:])[:24]
}

// decryptCredentialValue decrypts ZCode's `enc:v2:env:<fp>:<iv>.<tag>.<ct>` (and legacy `enc:v1:`)
// AES-256-GCM credential envelopes using ZCODE_CREDENTIAL_SECRET.
func decryptCredentialValue(raw, secret string) (string, error) {
	if raw == "" {
		return "", nil
	}
	if !strings.HasPrefix(raw, "enc:") {
		return raw, nil
	}
	if strings.HasPrefix(raw, zcodeSystemEncPrefix) {
		parts := strings.Split(strings.TrimPrefix(raw, zcodeSystemEncPrefix), ":")
		if len(parts) != 3 || parts[0] != "env" || len(parts[1]) != 24 {
			return "", errors.New("unsupported encrypted credential format")
		}
		if strings.TrimSpace(secret) == "" {
			return "", errors.New("ZCODE_CREDENTIAL_SECRET is empty")
		}
		key := zcodeSecretKey(secret)
		if zcodeKeyFingerprint(key) != parts[1] {
			return "", errors.New("credential secret fingerprint mismatch")
		}
		return openAESGCMBase64URL(parts[2], key)
	}
	if strings.HasPrefix(raw, zcodeLegacyEncPrefix) {
		payload := strings.TrimPrefix(raw, zcodeLegacyEncPrefix)
		candidates := []string{secret, strings.TrimSpace(secret)}
		for _, c := range candidates {
			if c == "" {
				continue
			}
			if out, err := openAESGCMBase64URL(payload, zcodeSecretKey(c)); err == nil {
				return out, nil
			}
		}
		return "", errors.New("failed to decrypt legacy credential")
	}
	return "", errors.New("unknown encrypted credential prefix")
}

func openAESGCMBase64URL(payload string, key []byte) (string, error) {
	parts := strings.Split(payload, ".")
	if len(parts) != 3 {
		return "", errors.New("invalid encrypted payload")
	}
	iv, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil || len(iv) != 12 {
		return "", errors.New("invalid encrypted iv")
	}
	tag, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil || len(tag) != 16 {
		return "", errors.New("invalid encrypted tag")
	}
	ct, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return "", errors.New("invalid encrypted ciphertext")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return "", err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	combined := make([]byte, len(ct)+len(tag))
	copy(combined, ct)
	copy(combined[len(ct):], tag)
	plain, err := aead.Open(nil, iv, combined, nil)
	if err != nil {
		return "", errors.New("credential decryption failed")
	}
	return string(plain), nil
}

func (m *Manager) loadRawCredentialMap() map[string]string {
	raw, err := os.ReadFile(m.credentialsPath())
	if err != nil {
		return nil
	}
	var direct map[string]string
	if json.Unmarshal(raw, &direct) == nil && direct != nil {
		return direct
	}
	var generic map[string]interface{}
	if json.Unmarshal(raw, &generic) != nil {
		return nil
	}
	out := make(map[string]string, len(generic))
	for k, v := range generic {
		if s, ok := v.(string); ok {
			out[k] = s
		}
	}
	return out
}

func (m *Manager) hasOAuthCredentials() bool {
	creds := m.loadRawCredentialMap()
	if len(creds) == 0 {
		return false
	}
	for k, v := range creds {
		if strings.TrimSpace(v) == "" {
			continue
		}
		if k == "oauth:zai:access_token" || k == "oauth:bigmodel:access_token" || k == "oauth:zai_cn:access_token" || k == "zcodejwttoken" {
			return true
		}
		if strings.HasPrefix(k, "account-provider:") && strings.HasSuffix(k, ":identity") {
			return true
		}
	}
	return false
}

func (m *Manager) inferActiveOAuthProviderFromCredentials() string {
	creds := m.loadRawCredentialMap()
	if secret, err := m.ensureCredentialSecret(); err == nil {
		if activeEnc := creds["oauth:active_provider"]; activeEnc != "" {
			if active, derr := decryptCredentialValue(activeEnc, secret); derr == nil {
				active = strings.TrimSpace(strings.ToLower(active))
				if active == "bigmodel" || active == "zai" {
					return active
				}
			}
		}
	}
	if strings.TrimSpace(creds["oauth:bigmodel:access_token"]) != "" && strings.TrimSpace(creds["oauth:zai:access_token"]) == "" {
		return "bigmodel"
	}
	if strings.TrimSpace(creds["oauth:zai:access_token"]) != "" {
		return "zai"
	}
	if strings.TrimSpace(creds["zcodejwttoken"]) != "" {
		return "zai"
	}
	return m.inferActiveOAuthProviderFromConfig()
}

// clearLocalOAuthCredentials removes OAuth/JWT/account-provider keys from credentials.json
// so Sign out never flickers back to Connected if `zcode logout` exits late or leaves stale keys.
func (m *Manager) clearLocalOAuthCredentials() {
	p := m.credentialsPath()
	raw, err := os.ReadFile(p)
	if err != nil {
		return
	}
	var generic map[string]interface{}
	if json.Unmarshal(raw, &generic) != nil || generic == nil {
		return
	}
	changed := false
	for k := range generic {
		if strings.HasPrefix(k, "oauth:") || k == "zcodejwttoken" || strings.HasPrefix(k, "account-provider:") {
			delete(generic, k)
			changed = true
		}
	}
	if !changed {
		return
	}
	if len(generic) == 0 {
		_ = os.Remove(p)
		return
	}
	if b, err := json.MarshalIndent(generic, "", "  "); err == nil {
		_ = os.WriteFile(p, append(b, '\n'), 0600)
	}
}

func zcodeAppVersion() string {
	if v := strings.TrimSpace(os.Getenv("ZCODE_APP_VERSION")); v != "" {
		return v
	}
	return defaultZCodeAppVersion
}

func (m *Manager) readTelemetryDeviceMid() string {
	raw, err := os.ReadFile(filepath.Join(m.stateRoot(), "telemetry-state.json"))
	if err != nil {
		return ""
	}
	var state struct {
		DeviceMid string `json:"deviceMid"`
	}
	if json.Unmarshal(raw, &state) != nil {
		return ""
	}
	return strings.TrimSpace(state.DeviceMid)
}

// checkStartPlanStatus queries ZCode's billing/balance endpoint to report active free/promo plans.
func (m *Manager) checkStartPlanStatus() (bool, string) {
	creds := m.loadRawCredentialMap()
	jwt, err := m.decryptCredentialKey(creds, "zcodejwttoken")
	jwt = strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(jwt, "Bearer "), "bearer "))
	if err != nil || jwt == "" {
		return false, ""
	}
	origin := strings.TrimRight(strings.TrimSpace(os.Getenv("ZCODE_ENDPOINT_ORIGIN")), "/")
	if origin == "" {
		origin = defaultZCodePlanOrigin
	}
	appVersion := zcodeAppVersion()
	headers := map[string]string{
		"Authorization":       "Bearer " + jwt,
		"X-ZCode-App-Version": appVersion,
		"User-Agent":          "ZCode/" + appVersion,
	}
	if deviceMid := m.readTelemetryDeviceMid(); deviceMid != "" {
		headers["X-Device-Mid"] = deviceMid
	}
	var resp struct {
		Code int `json:"code"`
		Data struct {
			Plans []struct {
				Name     string `json:"name"`
				PlanName string `json:"plan_name"`
				Title    string `json:"title"`
				Status   string `json:"status"`
			} `json:"plans"`
		} `json:"data"`
	}
	client := &http.Client{Timeout: 5 * time.Second}
	endpoint := origin + "/api/v1/zcode-plan/billing/balance?app_version=" + url.QueryEscape(appVersion)
	if _, err := doJSONRequest(client, http.MethodGet, endpoint, headers, nil, &resp); err != nil {
		return false, ""
	}
	if resp.Code != 0 || len(resp.Data.Plans) == 0 {
		return false, ""
	}
	for _, plan := range resp.Data.Plans {
		st := strings.TrimSpace(plan.Status)
		if st != "" && !strings.EqualFold(st, "active") {
			continue
		}
		label := strings.TrimSpace(plan.Name)
		if label == "" {
			label = strings.TrimSpace(plan.PlanName)
		}
		if label == "" {
			label = strings.TrimSpace(plan.Title)
		}
		if label == "" {
			label = "Start Plan"
		}
		return true, label
	}
	return false, ""
}

func (m *Manager) decryptCredentialKey(creds map[string]string, key string) (string, error) {
	raw, ok := creds[key]
	if !ok || strings.TrimSpace(raw) == "" {
		return "", nil
	}
	secret, err := m.ensureCredentialSecret()
	if err != nil {
		return "", err
	}
	return decryptCredentialValue(raw, secret)
}

func (m *Manager) loadBuiltinAccountProviders() []builtinAccountProviderRule {
	_, _, cfgPath, _ := m.ResolveRuntime()
	if cfgPath == "" {
		return nil
	}
	raw, err := os.ReadFile(cfgPath)
	if err != nil {
		return nil
	}
	var doc struct {
		Config struct {
			ProviderConfigRules struct {
				ProviderRules []struct {
					ProviderID string `json:"providerId"`
					Config     struct {
						Access struct {
							Type        string `json:"type"`
							AccountType string `json:"accountType"`
							Mode        string `json:"mode"`
						} `json:"access"`
						BuiltinModelIDs []string `json:"builtinModelIds"`
					} `json:"config"`
				} `json:"providerRules"`
			} `json:"providerConfigRules"`
		} `json:"config"`
	}
	if json.Unmarshal(raw, &doc) != nil {
		return nil
	}
	out := make([]builtinAccountProviderRule, 0, len(doc.Config.ProviderConfigRules.ProviderRules))
	for _, r := range doc.Config.ProviderConfigRules.ProviderRules {
		if r.ProviderID == "" || r.Config.Access.Type != "zhipu-account" {
			continue
		}
		out = append(out, builtinAccountProviderRule{
			ProviderID:  r.ProviderID,
			AccountType: r.Config.Access.AccountType,
			Mode:        r.Config.Access.Mode,
			ModelIDs:    r.Config.BuiltinModelIDs,
		})
	}
	return out
}

func (m *Manager) readLatestZCodeBuiltinRevision() string {
	logDir := filepath.Join(m.dataBaseDir(), ".zcode", "cli", "log")
	entries, err := os.ReadDir(logDir)
	if err != nil {
		return ""
	}
	names := make([]string, 0, len(entries))
	for _, e := range entries {
		if !e.IsDir() && strings.HasPrefix(e.Name(), "zcode-") && strings.HasSuffix(e.Name(), ".jsonl") {
			names = append(names, e.Name())
		}
	}
	sort.Sort(sort.Reverse(sort.StringSlice(names)))
	for _, name := range names {
		raw, err := os.ReadFile(filepath.Join(logDir, name))
		if err != nil {
			continue
		}
		lines := strings.Split(string(raw), "\n")
		for i := len(lines) - 1; i >= 0; i-- {
			ln := strings.TrimSpace(lines[i])
			if !strings.Contains(ln, "zcode_protocol.provider_registry.ready") {
				continue
			}
			var ev struct {
				Context struct {
					ConfigRevision string `json:"configRevision"`
				} `json:"context"`
			}
			if json.Unmarshal([]byte(ln), &ev) != nil || ev.Context.ConfigRevision == "" {
				continue
			}
			var parts []string
			if json.Unmarshal([]byte(ev.Context.ConfigRevision), &parts) == nil && len(parts) > 0 && strings.HasPrefix(parts[0], "zcode-builtin:") {
				return parts[0]
			}
			if strings.HasPrefix(ev.Context.ConfigRevision, "zcode-builtin:") {
				return ev.Context.ConfigRevision
			}
		}
	}
	return ""
}

func accountIdentityKey(providerID string) string {
	return "account-provider:" + strings.TrimSpace(providerID) + ":identity"
}

func accountAuthSourceKey(providerID string) string {
	return "account-provider:" + strings.TrimSpace(providerID) + ":auth-source"
}

func accountManualAPIKey(providerID, identity string) string {
	encoded := strings.ReplaceAll(url.QueryEscape(strings.TrimSpace(identity)), "+", "%20")
	return "account-provider:coding-plan:" + strings.TrimSpace(providerID) + ":account:" + encoded + ":api-key"
}

func oauthAccessTokenKey(family string) string {
	if family == "bigmodel" {
		return "oauth:bigmodel:access_token"
	}
	return "oauth:zai:access_token"
}

func computeAccountScope(providerID, family, identity, oauth string) string {
	b, _ := json.Marshal([]string{providerID, family, identity, oauth})
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func buildAccountProviderConfigPayload(builtinRev string, rules []builtinAccountProviderRule, creds map[string]string, secret string) (map[string]interface{}, int) {
	return buildAccountProviderConfigPayloadWithStartPlan(builtinRev, rules, creds, secret, true)
}

func buildAccountProviderConfigPayloadWithStartPlan(builtinRev string, rules []builtinAccountProviderRule, creds map[string]string, secret string, startPlanActive bool) (map[string]interface{}, int) {
	providers := make(map[string]interface{}, len(rules))
	states := make(map[string]interface{}, len(rules))
	entitledMap := make(map[string]bool, len(rules))
	entitledCount := 0
	hasStartPlanEntitled := false

	activeFamily := ""
	if encActive := creds["oauth:active_provider"]; encActive != "" {
		if dec, err := decryptCredentialValue(encActive, secret); err == nil {
			f := strings.TrimSpace(strings.ToLower(dec))
			if f == "zai" || f == "bigmodel" {
				activeFamily = f
			}
		}
	}
	hasJWT := false
	if encJWT := creds["zcodejwttoken"]; encJWT != "" {
		if dec, err := decryptCredentialValue(encJWT, secret); err == nil && strings.TrimSpace(dec) != "" {
			hasJWT = true
		}
	}
	if activeFamily == "" && hasJWT {
		if strings.TrimSpace(creds["oauth:bigmodel:access_token"]) != "" && strings.TrimSpace(creds["oauth:zai:access_token"]) == "" {
			activeFamily = "bigmodel"
		} else {
			activeFamily = "zai"
		}
	}

	for _, r := range rules {
		entitled := false
		if r.Mode == "start-plan" && r.AccountType != "" && len(r.ModelIDs) > 0 && hasJWT && startPlanActive {
			if activeFamily == r.AccountType {
				entitled = true
				hasStartPlanEntitled = true
			}
		} else if r.Mode == "individual-coding-plan" && r.AccountType != "" && len(r.ModelIDs) > 0 {
			identity := ""
			if encID := creds[accountIdentityKey(r.ProviderID)]; encID != "" {
				if dec, err := decryptCredentialValue(encID, secret); err == nil {
					identity = strings.TrimSpace(dec)
				}
			}
			if identity != "" {
				source := ""
				if encSrc := creds[accountAuthSourceKey(r.ProviderID)]; encSrc != "" {
					if dec, err := decryptCredentialValue(encSrc, secret); err == nil {
						source = strings.TrimSpace(dec)
					}
				}
				credKey := oauthAccessTokenKey(r.AccountType)
				if source == "manual" {
					credKey = accountManualAPIKey(r.ProviderID, identity)
				}
				if encTok := creds[credKey]; encTok != "" {
					if dec, err := decryptCredentialValue(encTok, secret); err == nil && strings.TrimSpace(dec) != "" {
						entitled = true
					}
				}
			}
		}
		entitledMap[r.ProviderID] = entitled
		providers[r.ProviderID] = map[string]interface{}{
			"access": map[string]interface{}{
				"type":     "zhipu-account",
				"entitled": entitled,
			},
		}
	}

	// Free Start Plan gets first priority as `current: true` when entitled.
	currentAssigned := false
	for _, r := range rules {
		entitled := entitledMap[r.ProviderID]
		if entitled {
			entitledCount++
			isCurrent := false
			if hasStartPlanEntitled {
				if r.Mode == "start-plan" && !currentAssigned {
					isCurrent = true
					currentAssigned = true
				}
			} else if !currentAssigned {
				isCurrent = true
				currentAssigned = true
			}
			states[r.ProviderID] = map[string]interface{}{
				"availability": "available",
				"entitled":     true,
				"current":      isCurrent,
			}
		} else {
			states[r.ProviderID] = map[string]interface{}{
				"availability": "unavailable",
				"entitled":     false,
			}
		}
	}
	revInput, _ := json.Marshal([]interface{}{builtinRev, providers, states})
	revSum := sha256.Sum256(revInput)
	return map[string]interface{}{
		"revision":                    "aura-account:" + hex.EncodeToString(revSum[:12]),
		"basedOnZCodeBuiltinRevision": builtinRev,
		"providers":                   providers,
		"states":                      states,
	}, entitledCount
}

func (m *Manager) syncAccountConfigBestEffort(p *process) {
	if !m.hasOAuthCredentials() {
		return
	}
	rules := m.loadBuiltinAccountProviders()
	if len(rules) == 0 {
		return
	}
	secret, err := m.ensureCredentialSecret()
	if err != nil || secret == "" {
		return
	}
	creds := m.loadRawCredentialMap()
	builtinRev := ""
	for attempt := 0; attempt < 10; attempt++ {
		builtinRev = m.readLatestZCodeBuiltinRevision()
		if builtinRev != "" {
			break
		}
		time.Sleep(150 * time.Millisecond)
	}
	if builtinRev == "" {
		m.addLog("[oauth] skipped provider/updateAccountConfig: builtin revision not found in log yet")
		return
	}
	startPlanActive, _ := m.checkStartPlanStatus()
	payload, entitled := buildAccountProviderConfigPayloadWithStartPlan(builtinRev, rules, creds, secret, startPlanActive)
	if entitled == 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if _, err := m.call(ctx, p, "provider/updateAccountConfig", payload); err != nil {
		m.addLog("[oauth] provider/updateAccountConfig failed: " + err.Error())
		return
	}
	m.addLog(fmt.Sprintf("[oauth] synced %d entitled account provider(s) with %s", entitled, builtinRev))
}

func (m *Manager) handleProviderRuntimeHeaders(p *process, msg wireMessage) {
	var params struct {
		ProviderID                      string `json:"providerId"`
		ExpectedAccountScope            string `json:"expectedAccountScope"`
		RejectedProjectTokenFingerprint string `json:"rejectedProjectTokenFingerprint"`
		AccountAccess                   *struct {
			Type        string `json:"type"`
			AccountType string `json:"accountType"`
			Mode        string `json:"mode"`
		} `json:"accountAccess"`
	}
	if err := json.Unmarshal(msg.Params, &params); err != nil {
		m.replyHeadersError(p, msg.ID, "invalid provider runtime headers request")
		return
	}
	providerID := strings.TrimSpace(params.ProviderID)
	if params.AccountAccess == nil || (params.AccountAccess.Mode != "individual-coding-plan" && params.AccountAccess.Mode != "start-plan") {
		m.replyHeadersError(p, msg.ID, "unsupported account provider mode for "+providerID)
		return
	}
	family := strings.TrimSpace(params.AccountAccess.AccountType)
	if family != "zai" && family != "bigmodel" {
		m.replyHeadersError(p, msg.ID, "missing account type for "+providerID)
		return
	}
	creds := m.loadRawCredentialMap()
	if params.AccountAccess.Mode == "start-plan" {
		jwt, jerr := m.decryptCredentialKey(creds, "zcodejwttoken")
		jwt = strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(jwt, "Bearer "), "bearer "))
		if jerr != nil || jwt == "" {
			m.replyHeadersError(p, msg.ID, "ZCode Start Plan token is missing; sign in again")
			return
		}
		_ = m.write(p, map[string]interface{}{
			"id": msg.ID,
			"result": map[string]interface{}{
				"headersApplied": true,
				"requestAuth": map[string]interface{}{
					"apiKey": jwt,
				},
			},
		})
		return
	}
	identity, err := m.decryptCredentialKey(creds, accountIdentityKey(providerID))
	identity = strings.TrimSpace(identity)
	if err != nil || identity == "" {
		m.replyHeadersError(p, msg.ID, "ZCode account credential is missing; sign in again")
		return
	}
	source, _ := m.decryptCredentialKey(creds, accountAuthSourceKey(providerID))
	source = strings.TrimSpace(source)
	if source == "manual" {
		manualKey, kerr := m.decryptCredentialKey(creds, accountManualAPIKey(providerID, identity))
		manualKey = strings.TrimSpace(manualKey)
		if kerr != nil || manualKey == "" {
			m.replyHeadersError(p, msg.ID, "Coding Plan API key is unavailable; re-enter it in ZCode settings")
			return
		}
		_ = m.write(p, map[string]interface{}{
			"id": msg.ID,
			"result": map[string]interface{}{
				"headersApplied": true,
				"requestAuth": map[string]interface{}{
					"apiKey": manualKey,
				},
			},
		})
		return
	}
	oauthTok, oerr := m.decryptCredentialKey(creds, oauthAccessTokenKey(family))
	oauthTok = strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(oauthTok, "Bearer "), "bearer "))
	if oerr != nil || oauthTok == "" {
		m.replyHeadersError(p, msg.ID, "ZCode OAuth session expired; sign in again")
		return
	}
	scope := computeAccountScope(providerID, family, identity, oauthTok)
	if params.ExpectedAccountScope != "" && params.ExpectedAccountScope != scope {
		m.replyHeadersError(p, msg.ID, "project_token_scope_invalidated")
		return
	}
	tok, apiKeyID, err := m.resolveProjectAccessToken(family, oauthTok, scope, params.RejectedProjectTokenFingerprint)
	if err != nil {
		m.replyHeadersError(p, msg.ID, err.Error())
		return
	}
	reqAuth := map[string]interface{}{
		"apiKey":       tok,
		"accountScope": scope,
	}
	if apiKeyID != "" {
		reqAuth["apiKeyId"] = apiKeyID
	}
	_ = m.write(p, map[string]interface{}{
		"id": msg.ID,
		"result": map[string]interface{}{
			"headersApplied": true,
			"requestAuth":    reqAuth,
		},
	})
}

func (m *Manager) replyHeadersError(p *process, id json.RawMessage, errMsg string) {
	_ = m.write(p, map[string]interface{}{
		"id": id,
		"result": map[string]interface{}{
			"headersApplied": false,
			"errorMessage":   errMsg,
		},
	})
}

func originForFamily(family string) string {
	if family == "bigmodel" {
		if v := strings.TrimRight(strings.TrimSpace(os.Getenv("BIGMODEL_API_BASE_URL")), "/"); v != "" {
			return v
		}
		return defaultBigModelAPIBase
	}
	if v := strings.TrimRight(strings.TrimSpace(os.Getenv("ZAI_API_BASE_URL")), "/"); v != "" {
		return v
	}
	return defaultZaiAPIBase
}

func (m *Manager) resolveProjectAccessToken(family, loginToken, scope, rejectedFP string) (string, string, error) {
	cache := m.oauthState()
	now := time.Now()
	cache.mu.Lock()
	if existing, ok := cache.tokens[scope]; ok {
		if rejectedFP != "" && existing.fingerprint == rejectedFP {
			delete(cache.tokens, scope)
		} else if now.Before(existing.expiresAt.Add(-projectTokenRefreshGap)) {
			tok, keyID := existing.token, existing.apiKeyId
			cache.mu.Unlock()
			return tok, keyID, nil
		}
	}
	var cachedOrg, cachedProj, cachedKeyID string
	if existing, ok := cache.tokens[scope]; ok {
		cachedOrg, cachedProj, cachedKeyID = existing.organizationId, existing.projectId, existing.apiKeyId
	}
	cache.mu.Unlock()

	origin := originForFamily(family)
	orgID, projID, apiKeyID := cachedOrg, cachedProj, cachedKeyID
	if orgID == "" || projID == "" || apiKeyID == "" {
		var err error
		orgID, projID, apiKeyID, err = resolveProjectKeyLocation(cache.client, origin, family, loginToken)
		if err != nil {
			return "", "", err
		}
	}
	tok, expiresIn, status, err := issueProjectAccessToken(cache.client, origin, orgID, projID, apiKeyID, loginToken)
	if err != nil && status == http.StatusNotFound {
		orgID, projID, apiKeyID, err = resolveProjectKeyLocation(cache.client, origin, family, loginToken)
		if err != nil {
			return "", "", err
		}
		tok, expiresIn, _, err = issueProjectAccessToken(cache.client, origin, orgID, projID, apiKeyID, loginToken)
	}
	if err != nil {
		return "", "", err
	}
	fpSum := sha256.Sum256([]byte(tok))
	entry := &cachedProjectToken{
		token:          tok,
		fingerprint:    hex.EncodeToString(fpSum[:]),
		apiKeyId:       apiKeyID,
		organizationId: orgID,
		projectId:      projID,
		accountScope:   scope,
		expiresAt:      time.Now().Add(time.Duration(expiresIn) * time.Second),
	}
	cache.mu.Lock()
	cache.tokens[scope] = entry
	cache.mu.Unlock()
	return tok, apiKeyID, nil
}

func doJSONRequest(client *http.Client, method, targetURL string, headers map[string]string, body interface{}, out interface{}) (int, error) {
	var bodyReader io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return 0, err
		}
		bodyReader = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, targetURL, bodyReader)
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := client.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 256<<10))
	if err != nil {
		return resp.StatusCode, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return resp.StatusCode, fmt.Errorf("HTTP %d from %s", resp.StatusCode, targetURL)
	}
	if out != nil && json.Unmarshal(data, out) != nil {
		return resp.StatusCode, errors.New("project_token_invalid_response")
	}
	return resp.StatusCode, nil
}

func resolveProjectKeyLocation(client *http.Client, origin, family, loginToken string) (string, string, string, error) {
	var customerResp struct {
		Data struct {
			Organizations []struct {
				OrganizationID   string `json:"organizationId"`
				OrganizationName string `json:"organizationName"`
				Projects         []struct {
					ProjectID   string `json:"projectId"`
					ProjectName string `json:"projectName"`
				} `json:"projects"`
			} `json:"organizations"`
		} `json:"data"`
	}
	if _, err := doJSONRequest(client, http.MethodGet, origin+"/api/biz/customer/getCustomerInfo", map[string]string{
		"Authorization": loginToken,
	}, nil, &customerResp); err != nil {
		return "", "", "", err
	}
	orgs := customerResp.Data.Organizations
	if len(orgs) == 0 {
		return "", "", "", errors.New("project_token_project_unavailable")
	}
	org := orgs[0]
	for _, o := range orgs {
		if strings.Contains(o.OrganizationName, defaultOrgNameCN) && o.OrganizationID != "" && len(o.Projects) > 0 {
			org = o
			break
		}
	}
	if len(org.Projects) == 0 || org.OrganizationID == "" {
		return "", "", "", errors.New("project_token_project_unavailable")
	}
	proj := org.Projects[0]
	for _, p := range org.Projects {
		if strings.Contains(p.ProjectName, defaultProjectNameCN) && p.ProjectID != "" {
			proj = p
			break
		}
	}
	if proj.ProjectID == "" {
		return "", "", "", errors.New("project_token_project_unavailable")
	}
	keyURL := fmt.Sprintf("%s/api/biz/v1/organization/%s/projects/%s/api_keys", origin, url.PathEscape(org.OrganizationID), url.PathEscape(proj.ProjectID))
	authHeader := loginToken
	if family == "zai" {
		authHeader = "Bearer " + loginToken
	}
	var listResp struct {
		Data []struct {
			APIKey string `json:"apiKey"`
			Name   string `json:"name"`
		} `json:"data"`
	}
	if _, err := doJSONRequest(client, http.MethodGet, keyURL, map[string]string{
		"Authorization": authHeader,
	}, nil, &listResp); err != nil {
		return "", "", "", err
	}
	for _, k := range listResp.Data {
		if k.Name == "zcode-api-key" && strings.TrimSpace(k.APIKey) != "" {
			return org.OrganizationID, proj.ProjectID, k.APIKey, nil
		}
	}
	var createResp struct {
		Data struct {
			APIKey string `json:"apiKey"`
		} `json:"data"`
	}
	if _, err := doJSONRequest(client, http.MethodPost, keyURL, map[string]string{
		"Authorization": authHeader,
	}, map[string]interface{}{
		"name":       "zcode-api-key",
		"usageScene": codingPlanUsageScene,
	}, &createResp); err != nil {
		return "", "", "", err
	}
	if strings.TrimSpace(createResp.Data.APIKey) == "" {
		return "", "", "", errors.New("project_token_invalid_response")
	}
	return org.OrganizationID, proj.ProjectID, createResp.Data.APIKey, nil
}

func issueProjectAccessToken(client *http.Client, origin, orgID, projID, apiKeyID, loginToken string) (string, float64, int, error) {
	tokenURL := fmt.Sprintf("%s/api/biz/v1/organization/%s/projects/%s/api_keys/%s/access_tokens",
		origin, url.PathEscape(orgID), url.PathEscape(projID), url.PathEscape(apiKeyID))
	var resp struct {
		Code interface{} `json:"code"`
		Data struct {
			Enable      *bool   `json:"enable"`
			AccessToken string  `json:"accessToken"`
			ExpiresIn   float64 `json:"expiresIn"`
		} `json:"data"`
	}
	status, err := doJSONRequest(client, http.MethodPost, tokenURL, map[string]string{
		"Authorization": "Bearer " + loginToken,
	}, map[string]interface{}{
		"clientType":    "zcode",
		"clientVersion": projectTokenClientVer,
	}, &resp)
	if err != nil {
		return "", 0, status, err
	}
	if resp.Data.Enable != nil && !*resp.Data.Enable {
		return "", 0, status, errors.New("project_token_disabled")
	}
	if strings.TrimSpace(resp.Data.AccessToken) == "" || resp.Data.ExpiresIn <= 0 {
		return "", 0, status, errors.New("project_token_invalid_response")
	}
	return resp.Data.AccessToken, resp.Data.ExpiresIn, status, nil
}
