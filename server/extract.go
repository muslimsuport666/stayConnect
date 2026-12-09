package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"
)

var (
	errExtractDisabled = errors.New("OCR is not configured on the server")
	errBadImage        = errors.New("body must be a JPEG, PNG or WebP image")
	macRe              = regexp.MustCompile(`^[0-9A-F]{2}(:[0-9A-F]{2}){5}$`)
)

type quotaError struct{ msg string }

func (e *quotaError) Error() string { return e.msg }

type ExtractedNetwork struct {
	SSID       string  `json:"ssid"`
	Password   *string `json:"password"`
	Security   string  `json:"security"`
	BSSID      *string `json:"bssid"`
	Band       *string `json:"band"`
	Confidence float64 `json:"confidence"`
}

type ExtractResult struct {
	IsRouterLabel bool               `json:"isRouterLabel"`
	Networks      []ExtractedNetwork `json:"networks"`
	Model         string             `json:"model"`
	// Router — всё, что модель узнала об устройстве на фото (для библиотеки знаний), JSON как есть.
	Router json.RawMessage `json:"router,omitempty"`
}

type Extractor struct {
	apiKey      string
	baseURL     string // OpenAI-совместимый эндпоинт; по умолчанию OpenRouter
	models      []string
	perUser     int
	global      int
	client      *http.Client
	mu          sync.Mutex
	day         string
	used        map[string]int
	globalCount int
}

func newExtractor(apiKey, baseURL string, models []string, perUser, global int) *Extractor {
	if baseURL == "" {
		baseURL = "https://openrouter.ai/api/v1"
	}
	e := &Extractor{apiKey: apiKey, baseURL: strings.TrimRight(baseURL, "/"), models: models,
		perUser: perUser, global: global, used: map[string]int{}}
	// Локальные модели на CPU медленные — даём им больше времени.
	timeout := 180 * time.Second
	if !e.isOpenRouter() {
		timeout = 900 * time.Second
	}
	e.client = &http.Client{Timeout: timeout}
	return e
}

// isOpenRouter — работаем ли с облачным OpenRouter (иначе локальная модель: своя модель, без provider-блока).
func (e *Extractor) isOpenRouter() bool { return strings.HasPrefix(e.baseURL, "https://openrouter.ai") }

func (e *Extractor) take(user string) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if today := time.Now().UTC().Format("2006-01-02"); today != e.day {
		e.day, e.used, e.globalCount = today, map[string]int{}, 0
	}
	if e.used[user] >= e.perUser {
		return &quotaError{fmt.Sprintf("daily OCR limit reached (%d photos per user)", e.perUser)}
	}
	if e.globalCount >= e.global {
		return &quotaError{"daily OCR limit of the server reached"}
	}
	e.used[user]++
	e.globalCount++
	return nil
}

const systemPrompt = `You read photos of Wi-Fi routers, modems, ONT terminals and their labels/stickers, ` +
	`and also photos/screenshots of Wi-Fi credential cards or settings screens.
Extract every Wi-Fi network whose name (SSID) is visible.
Rules:
- Copy SSID and password EXACTLY, character by character, preserving case. Carefully distinguish 0/O, 1/l/I, 5/S, 8/B, 2/Z.
- The Wi-Fi password is usually labeled "Wireless Password", "WLAN Key", "Wi-Fi Key", "Network Key", "WPA Key", "PSK", "Password", "Пароль Wi-Fi", "Ключ сети".
- A "WPS PIN" (usually 8 digits) is NOT the Wi-Fi password. Router web-admin login/password (e.g. "admin/admin", "Username", "Login") is NOT the Wi-Fi password — ignore it.
- If the label shows two SSIDs (e.g. 2.4 GHz and 5 GHz) return two networks; if one shared password is printed, use it for both. Set band to "2.4", "5", "6" or null.
- bssid: only a MAC printed as WLAN/Wi-Fi/Wireless MAC, or the only MAC on the label. Normalize to AA:BB:CC:DD:EE:FF. Otherwise null.
- security: "WPA" if a password is present (WPA/WPA2/WPA3), "WEP" only if explicitly WEP, "OPEN" if explicitly no password, else "UNKNOWN".
- confidence: 0..1, how sure you are that SSID and password are read correctly.
- If the photo has nothing to do with Wi-Fi credentials, set is_router_label=false and networks=[].
` + routerPrompt

// routerPrompt — сбор сведений об устройстве для библиотеки знаний (тот же текст в OpenRouter.kt).
const routerPrompt = `Also fill "router" with everything you can learn about the network device in the photo, for a knowledge base of router models:
- is_network_device: true if a router, modem, ONT, mesh unit, repeater, access point or its label/box/manual is shown.
- device_type: one of router, modem, ont, mesh, repeater, access_point, switch, other; null if not a network device.
- manufacturer, model, hardware_version (e.g. "V2.0"), firmware_version, isp (operator branding, e.g. "Rostelecom", "Beeline"), serial_number, product_code (P/N, EAN), fcc_id, manufacture_date, country_of_origin, power_input (e.g. "12V 1A"), default_admin_url (e.g. "192.168.0.1", "tplinkwifi.net"), default_admin_login, default_admin_password: copy exactly as printed, null if not visible. Never guess.
- wifi_standards: e.g. ["802.11ax", "Wi-Fi 6", "AC1200"]; bands: e.g. ["2.4", "5"]; [] if unknown.
- macs: every MAC address on the label with its caption, e.g. {"label": "WAN MAC", "mac": "AA:BB:CC:DD:EE:FF"}.
- ports: visible ports and buttons (e.g. "4×LAN 1G, WAN, USB 3.0, WPS/Reset").
- other_text: all remaining legible text from the label, verbatim, one item per line — EXCEPT Wi-Fi passwords and WPS PIN.
- description: 2–4 sentences in Russian about the DEVICE ONLY: type, look (color, shape, antennas, LEDs, buttons, port layout), branding, label contents, condition. Do not mention people, rooms, furniture, location or other objects.`

var responseSchema = map[string]any{
	"type":                 "object",
	"additionalProperties": false,
	"required":             []string{"is_router_label", "networks", "router"},
	"properties": map[string]any{
		"is_router_label": map[string]any{"type": "boolean"},
		"router":          routerSchema,
		"networks": map[string]any{
			"type": "array",
			"items": map[string]any{
				"type":                 "object",
				"additionalProperties": false,
				"required":             []string{"ssid", "password", "security", "bssid", "band", "confidence"},
				"properties": map[string]any{
					"ssid":       map[string]any{"type": "string"},
					"password":   map[string]any{"type": []string{"string", "null"}},
					"security":   map[string]any{"type": "string", "enum": []string{"WPA", "WEP", "OPEN", "UNKNOWN"}},
					"bssid":      map[string]any{"type": []string{"string", "null"}},
					"band":       map[string]any{"type": []string{"string", "null"}},
					"confidence": map[string]any{"type": "number"},
				},
			},
		},
	},
}

func nullableStr() map[string]any { return map[string]any{"type": []string{"string", "null"}} }

var routerStrFields = []string{"device_type", "manufacturer", "model", "hardware_version", "firmware_version", "isp",
	"serial_number", "product_code", "fcc_id", "manufacture_date", "country_of_origin", "power_input",
	"default_admin_url", "default_admin_login", "default_admin_password", "ports", "other_text"}

var routerSchema = func() map[string]any {
	props := map[string]any{
		"is_network_device": map[string]any{"type": "boolean"},
		"description":       map[string]any{"type": "string"},
		"wifi_standards":    map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
		"bands":             map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
		"macs": map[string]any{"type": "array", "items": map[string]any{
			"type": "object", "additionalProperties": false, "required": []string{"label", "mac"},
			"properties": map[string]any{"label": map[string]any{"type": "string"}, "mac": map[string]any{"type": "string"}},
		}},
	}
	req := []string{"is_network_device", "description", "wifi_standards", "bands", "macs"}
	for _, f := range routerStrFields {
		props[f] = nullableStr()
		req = append(req, f)
	}
	return map[string]any{"type": "object", "additionalProperties": false, "required": req, "properties": props}
}()

// pickModels ставит модель, выбранную в приложении, первой — только если сервер её разрешает.
func (e *Extractor) pickModels(preferred string) []string {
	for _, m := range e.models {
		if m == preferred {
			out := []string{m}
			for _, o := range e.models {
				if o != m {
					out = append(out, o)
				}
			}
			return out
		}
	}
	return e.models
}

func (e *Extractor) Extract(ctx context.Context, user string, image []byte, preferredModel string) (*ExtractResult, error) {
	if (e.apiKey == "" && e.isOpenRouter()) || len(e.models) == 0 {
		return nil, errExtractDisabled
	}
	mime := http.DetectContentType(image)
	if mime != "image/jpeg" && mime != "image/png" && mime != "image/webp" {
		return nil, errBadImage
	}
	if err := e.take(user); err != nil {
		return nil, err
	}

	payload := map[string]any{
		"messages": []any{
			map[string]any{"role": "system", "content": systemPrompt},
			map[string]any{"role": "user", "content": []any{
				map[string]any{"type": "text", "text": "Extract Wi-Fi credentials from this photo."},
				map[string]any{"type": "image_url", "image_url": map[string]any{
					"url": "data:" + mime + ";base64," + base64.StdEncoding.EncodeToString(image),
				}},
			}},
		},
		"response_format": map[string]any{
			"type":        "json_schema",
			"json_schema": map[string]any{"name": "wifi_label", "strict": true, "schema": responseSchema},
		},
		"temperature": 0,
		"max_tokens":  2500,
	}
	if e.isOpenRouter() {
		payload["models"] = e.pickModels(preferredModel) // первая основная, остальные запасные
		// Фото содержат пароли: только провайдеры, которые не сохраняют и не обучаются на данных.
		payload["provider"] = map[string]any{"require_parameters": true, "data_collection": "deny"}
	} else {
		payload["model"] = e.pickModels(preferredModel)[0] // локальная модель: одна
	}
	body, _ := json.Marshal(payload)
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, e.baseURL+"/chat/completions", bytes.NewReader(body))
	if e.apiKey != "" {
		req.Header.Set("Authorization", "Bearer "+e.apiKey)
	}
	req.Header.Set("Content-Type", "application/json")
	if e.isOpenRouter() {
		req.Header.Set("X-Title", "stayConnect")
	}

	resp, err := e.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("ocr %d: %s", resp.StatusCode, truncate(string(raw), 300))
	}
	var or struct {
		Model   string `json:"model"`
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
		Error *struct {
			Message string `json:"message"`
		} `json:"error"`
	}
	if err := json.Unmarshal(raw, &or); err != nil {
		return nil, fmt.Errorf("openrouter: bad response")
	}
	if or.Error != nil {
		return nil, fmt.Errorf("openrouter: %s", or.Error.Message)
	}
	if len(or.Choices) == 0 {
		return nil, fmt.Errorf("openrouter: empty response")
	}
	return parseModelOutput(or.Choices[0].Message.Content, or.Model)
}

func parseModelOutput(content, model string) (*ExtractResult, error) {
	content = strings.TrimSpace(content)
	content = strings.TrimPrefix(content, "```json")
	content = strings.TrimPrefix(content, "```")
	content = strings.TrimSuffix(strings.TrimSpace(content), "```")
	var out struct {
		IsRouterLabel bool               `json:"is_router_label"`
		Networks      []ExtractedNetwork `json:"networks"`
		Router        json.RawMessage    `json:"router"`
	}
	if err := json.Unmarshal([]byte(content), &out); err != nil {
		return nil, fmt.Errorf("model returned invalid JSON")
	}
	res := &ExtractResult{IsRouterLabel: out.IsRouterLabel, Networks: []ExtractedNetwork{}, Model: model}
	if len(out.Router) > 0 && out.Router[0] == '{' {
		res.Router = out.Router
	}
	for _, n := range out.Networks {
		n.SSID = strings.TrimSpace(n.SSID)
		if n.SSID == "" || len(n.SSID) > 32 {
			continue
		}
		if n.BSSID != nil {
			mac := strings.ToUpper(strings.ReplaceAll(strings.TrimSpace(*n.BSSID), "-", ":"))
			if macRe.MatchString(mac) {
				n.BSSID = &mac
			} else {
				n.BSSID = nil
			}
		}
		switch n.Security {
		case "WPA", "WEP", "OPEN":
		default:
			if n.Password != nil && *n.Password != "" {
				n.Security = "WPA"
			} else {
				n.Security = "UNKNOWN"
			}
		}
		res.Networks = append(res.Networks, n)
	}
	return res, nil
}

func truncate(s string, n int) string {
	if len(s) > n {
		return s[:n] + "…"
	}
	return s
}
