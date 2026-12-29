// Package acp is the shared Agent Client Protocol v1 client used by every
// stdio-ACP coding agent (qwen --acp, kilo acp, goose acp).
//
// Wire format: newline-delimited JSON-RPC 2.0 over the child process's
// stdin/stdout. The agent sends session/update notifications while a
// session/prompt request is in flight and may send server->client requests
// (session/request_permission, fs/read_text_file, fs/write_text_file) that
// must be answered for the turn to continue.
//
// This package only speaks the protocol. Process lifecycle, HTTP/WS exposure
// to the app, transcripts and attention wiring live in each agent's package
// (pkg/qwen, pkg/kilo, pkg/goose), the same way pkg/zcode is organised.
package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const ProtocolVersion = 1

// RPCError is a JSON-RPC error object returned by (or sent to) the agent.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string {
	if e == nil {
		return ""
	}
	if len(e.Data) > 0 {
		return fmt.Sprintf("jsonrpc error %d: %s (%s)", e.Code, e.Message, string(e.Data))
	}
	return fmt.Sprintf("jsonrpc error %d: %s", e.Code, e.Message)
}

// ClientInfo identifies this side of the connection during initialize.
type ClientInfo struct {
	Name    string `json:"name"`
	Title   string `json:"title,omitempty"`
	Version string `json:"version"`
}

// ClientCapabilities describes what the client can do for the agent.
type ClientCapabilities struct {
	FS *FSCapabilities `json:"fs,omitempty"`
	// Terminal is false: the bridge has no ACP terminal host; agents fall back
	// to running commands themselves.
	Terminal bool `json:"terminal,omitempty"`
}

type FSCapabilities struct {
	ReadTextFile  bool `json:"readTextFile"`
	WriteTextFile bool `json:"writeTextFile"`
}

// MCPServer is one entry of session/new's mcpServers (empty in the bridge for now).
type MCPServer map[string]interface{}

// AgentInfo / AuthMethod / InitializeResult mirror the initialize response.
type AgentInfo struct {
	Name    string `json:"name"`
	Title   string `json:"title,omitempty"`
	Version string `json:"version,omitempty"`
}

type AuthMethod struct {
	ID          string          `json:"id"`
	Name        string          `json:"name,omitempty"`
	Description string          `json:"description,omitempty"`
	Meta        json.RawMessage `json:"_meta,omitempty"`
}

type InitializeResult struct {
	ProtocolVersion   int             `json:"protocolVersion"`
	AgentInfo         AgentInfo       `json:"agentInfo"`
	AgentCapabilities json.RawMessage `json:"agentCapabilities,omitempty"`
	AuthMethods       []AuthMethod    `json:"authMethods,omitempty"`
	Raw               json.RawMessage `json:"-"`
}

// ContentBlock is a prompt block. Only the types the bridge sends are modelled;
// Text and Image cover everything the app attaches today.
type ContentBlock struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	Data     string `json:"data,omitempty"`
	MimeType string `json:"mimeType,omitempty"`
	URI      string `json:"uri,omitempty"`
	Name     string `json:"name,omitempty"`
}

// TextBlock builds a text prompt block.
func TextBlock(text string) ContentBlock {
	return ContentBlock{Type: "text", Text: text}
}

// ImageBlock builds an inline base64 image prompt block.
func ImageBlock(mimeType, base64Data string) ContentBlock {
	return ContentBlock{Type: "image", MimeType: mimeType, Data: base64Data}
}

// Update is one parsed session/update payload.
type Update struct {
	SessionUpdate string          `json:"sessionUpdate"`
	Content       *UpdateContent  `json:"content,omitempty"`
	ToolCallID    string          `json:"toolCallId,omitempty"`
	Title         string          `json:"title,omitempty"`
	Kind          string          `json:"kind,omitempty"`
	Status        string          `json:"status,omitempty"`
	Raw           json.RawMessage `json:"-"`
	SessionID     string          `json:"-"`
}

type UpdateContent struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	Data     string `json:"data,omitempty"`
	MimeType string `json:"mimeType,omitempty"`
	URI      string `json:"uri,omitempty"`
	Name     string `json:"name,omitempty"`
}

// Text is the chunk text for agent_message_chunk / agent_thought_chunk updates.
func (u Update) Text() string {
	if u.Content == nil {
		return ""
	}
	return u.Content.Text
}

// ToolCallRef is the tool call summary carried by session/request_permission.
type ToolCallRef struct {
	ToolCallID string `json:"toolCallId"`
	Title      string `json:"title,omitempty"`
	Kind       string `json:"kind,omitempty"`
	Status     string `json:"status,omitempty"`
}

// PermissionOption is one choice offered by the agent for a permission request.
type PermissionOption struct {
	OptionID string `json:"optionId"`
	Name     string `json:"name"`
	Kind     string `json:"kind"` // allow_once | allow_always | reject_once | reject_always
}

type PermissionRequest struct {
	SessionID string             `json:"sessionId"`
	ToolCall  ToolCallRef        `json:"toolCall"`
	Options   []PermissionOption `json:"options"`
	Raw       json.RawMessage    `json:"-"`
}

type PermissionOutcome struct {
	Outcome  string `json:"outcome"` // selected | cancelled
	OptionID string `json:"optionId,omitempty"`
}

type PermissionResponse struct {
	Outcome PermissionOutcome `json:"outcome"`
}

// SelectedOutcome is the usual "allow once" reply.
func SelectedOutcome(optionID string) PermissionResponse {
	return PermissionResponse{Outcome: PermissionOutcome{Outcome: "selected", OptionID: optionID}}
}

// AllowOption returns the first option of the wanted kind (e.g. "allow_once").
func (r PermissionRequest) AllowOption(kind string) (string, bool) {
	for _, o := range r.Options {
		if o.Kind == kind {
			return o.OptionID, true
		}
	}
	return "", false
}

// PromptResult is the session/prompt response.
type PromptResult struct {
	StopReason string          `json:"stopReason"`
	Raw        json.RawMessage `json:"-"`
}

// FSReadRequest is the fs/read_text_file server request.
type FSReadRequest struct {
	SessionID string `json:"sessionId,omitempty"`
	Path      string `json:"path"`
	Line      int    `json:"line,omitempty"`
	Limit     int    `json:"limit,omitempty"`
}

// FSWriteRequest is the fs/write_text_file server request.
type FSWriteRequest struct {
	SessionID string `json:"sessionId,omitempty"`
	Path      string `json:"path"`
	Content   string `json:"content"`
}

// Config configures a Client. Path+Args are spawned directly (no shell).
type Config struct {
	Path string
	Args []string
	Dir  string
	// Env entries are appended to os.Environ(). An entry "K=V" overrides.
	Env []string
	// StripEnv names environment variables to drop from the inherited os.Environ()
	// before applying Env (e.g. "LD_PRELOAD" on Termux so glibc/musl children load).
	StripEnv []string

	ClientInfo   ClientInfo
	Capabilities *ClientCapabilities // nil = advertise fs only when handlers are set

	FSRead  func(ctx context.Context, req FSReadRequest) (string, error)
	FSWrite func(ctx context.Context, req FSWriteRequest) error

	// OnUpdate receives every session/update notification from the agent in
	// order, on the client's read loop. It must not block: hand off to a
	// buffered channel if the consumer can be slow.
	OnUpdate func(u Update)
	// OnPermission is asked for every session/request_permission request.
	// If nil, the request is cancelled.
	OnPermission func(ctx context.Context, req PermissionRequest) PermissionResponse
	// OnRequest handles any other server->client request. Returning (nil, nil)
	// answers null; returning an error sends a JSON-RPC internal error.
	OnRequest func(ctx context.Context, method string, params json.RawMessage) (interface{}, error)
	// OnNotification receives non session/update notifications (e.g. session/cancel echoes).
	OnNotification func(method string, params json.RawMessage)
	OnExit         func(err error)
	// OnStderr receives each stderr line from the child (also kept in RecentStderr).
	OnStderr func(line string)

	// InitializeTimeout caps Initialize when ctx has no earlier deadline. Default 120s
	// (qwen --acp cold start on device measured 17-48s on Node 26).
	InitializeTimeout time.Duration
	// Logf receives protocol/debug logs. Optional.
	Logf func(format string, args ...interface{})
}

// Client is a live ACP stdio connection to one agent process.
type Client struct {
	cfg Config

	cmd    *exec.Cmd
	stdin  io.WriteCloser
	writeM sync.Mutex

	mu      sync.Mutex
	nextID  int64
	pending map[int64]chan *rpcMessage
	started bool
	closed  bool
	init    *InitializeResult

	stderrM sync.Mutex
	stderr  []string

	done      chan struct{}
	exitErr   error
	exitOnce  sync.Once
	closeOnce sync.Once
}

type rpcMessage struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *RPCError       `json:"error,omitempty"`
}

func New(cfg Config) *Client {
	if cfg.InitializeTimeout <= 0 {
		cfg.InitializeTimeout = 120 * time.Second
	}
	if cfg.ClientInfo.Name == "" {
		cfg.ClientInfo = ClientInfo{Name: "aura-bridge", Title: "Aura", Version: "1.0.0"}
	}
	return &Client{
		cfg:     cfg,
		pending: map[int64]chan *rpcMessage{},
		done:    make(chan struct{}),
	}
}

func (c *Client) logf(format string, args ...interface{}) {
	if c.cfg.Logf != nil {
		c.cfg.Logf(format, args...)
	}
}

// Start spawns the agent process and begins reading its stdout.
func (c *Client) Start() error {
	c.mu.Lock()
	if c.started {
		c.mu.Unlock()
		return nil
	}
	if c.cfg.Path == "" {
		c.mu.Unlock()
		return errors.New("acp: empty executable path")
	}
	c.started = true
	c.mu.Unlock()

	fail := func(err error) error {
		c.mu.Lock()
		c.started = false
		c.mu.Unlock()
		return err
	}
	cmd := exec.Command(c.cfg.Path, c.cfg.Args...)
	cmd.Dir = c.cfg.Dir
	cmd.Env = mergeEnv(filterEnv(os.Environ(), c.cfg.StripEnv), c.cfg.Env)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return fail(fmt.Errorf("acp: stdin pipe: %w", err))
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return fail(fmt.Errorf("acp: stdout pipe: %w", err))
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return fail(fmt.Errorf("acp: stderr pipe: %w", err))
	}
	if err := cmd.Start(); err != nil {
		return fail(fmt.Errorf("acp: start %s: %w", filepath.Base(c.cfg.Path), err))
	}
	c.cmd = cmd
	c.stdin = stdin

	go c.readLoop(stdout)
	go c.stderrLoop(stderr)
	go c.waitLoop(cmd)
	return nil
}

func filterEnv(base, strip []string) []string {
	if len(strip) == 0 {
		return base
	}
	drop := make(map[string]bool, len(strip))
	for _, k := range strip {
		drop[strings.ToUpper(k)] = true
	}
	out := make([]string, 0, len(base))
	for _, kv := range base {
		k := kv
		if i := strings.IndexByte(kv, '='); i >= 0 {
			k = kv[:i]
		}
		if !drop[strings.ToUpper(k)] {
			out = append(out, kv)
		}
	}
	return out
}

func mergeEnv(base, extra []string) []string {
	if len(extra) == 0 {
		return base
	}
	// Keep last occurrence per key, preserving order of base then overriding extras.
	out := make([]string, 0, len(base)+len(extra))
	idx := map[string]int{}
	add := func(kv string) {
		k := kv
		if i := strings.IndexByte(kv, '='); i >= 0 {
			k = kv[:i]
		}
		if i, ok := idx[k]; ok {
			out[i] = kv
			return
		}
		idx[k] = len(out)
		out = append(out, kv)
	}
	for _, kv := range base {
		add(kv)
	}
	for _, kv := range extra {
		add(kv)
	}
	return out
}

func (c *Client) stderrLoop(r io.Reader) {
	rd := bufio.NewReaderSize(r, 64<<10)
	for {
		line, err := rd.ReadString('\n')
		if line != "" {
			line = strings.TrimRight(line, "\r\n")
			if line != "" {
				c.stderrM.Lock()
				c.stderr = append(c.stderr, line)
				if len(c.stderr) > 100 {
					c.stderr = c.stderr[len(c.stderr)-100:]
				}
				c.stderrM.Unlock()
				if c.cfg.OnStderr != nil {
					c.cfg.OnStderr(line)
				}
			}
		}
		if err != nil {
			return
		}
	}
}

// RecentStderr returns up to the last n stderr lines (newest last).
func (c *Client) RecentStderr(n int) []string {
	c.stderrM.Lock()
	defer c.stderrM.Unlock()
	if n <= 0 || n > len(c.stderr) {
		n = len(c.stderr)
	}
	out := make([]string, n)
	copy(out, c.stderr[len(c.stderr)-n:])
	return out
}

func (c *Client) waitLoop(cmd *exec.Cmd) {
	err := cmd.Wait()
	c.exitOnce.Do(func() {
		c.exitErr = err
		close(c.done)
		c.failPending(fmt.Errorf("acp: agent exited: %v", exitSummary(err, c.RecentStderr(5))))
		if c.cfg.OnExit != nil {
			c.cfg.OnExit(err)
		}
	})
}

func exitSummary(err error, tail []string) error {
	if err == nil {
		if len(tail) > 0 {
			return fmt.Errorf("exit status 0 (stderr: %s)", strings.Join(tail, " | "))
		}
		return errors.New("exit status 0")
	}
	if len(tail) > 0 {
		return fmt.Errorf("%v (stderr: %s)", err, strings.Join(tail, " | "))
	}
	return err
}

func (c *Client) failPending(err error) {
	c.mu.Lock()
	p := c.pending
	c.pending = map[int64]chan *rpcMessage{}
	c.mu.Unlock()
	for _, ch := range p {
		select {
		case ch <- &rpcMessage{Error: &RPCError{Code: -32099, Message: err.Error()}}:
		default:
		}
	}
}

func (c *Client) readLoop(r io.Reader) {
	rd := bufio.NewReaderSize(r, 256<<10)
	for {
		line, err := rd.ReadBytes('\n')
		if trimmed := strings.TrimSpace(string(line)); trimmed != "" {
			c.handleLine([]byte(trimmed))
		}
		if err != nil {
			if !errors.Is(err, io.EOF) {
				c.logf("acp stdout read: %v", err)
			}
			return
		}
	}
}

func (c *Client) handleLine(line []byte) {
	var msg rpcMessage
	if err := json.Unmarshal(line, &msg); err != nil {
		c.logf("acp non-JSON line: %.300s", string(line))
		return
	}
	hasID := len(msg.ID) > 0 && string(msg.ID) != "null"
	switch {
	case msg.Method != "" && hasID:
		// Server -> client request. Handle off the read loop so a permission
		// wait never blocks streaming updates or other responses.
		go c.handleServerRequest(msg)
	case msg.Method != "":
		c.handleNotification(msg)
	case hasID:
		var id int64
		if json.Unmarshal(msg.ID, &id) != nil {
			c.logf("acp response with non-numeric id: %s", string(msg.ID))
			return
		}
		c.mu.Lock()
		ch := c.pending[id]
		delete(c.pending, id)
		c.mu.Unlock()
		if ch != nil {
			ch <- &msg
		}
	case msg.Error != nil:
		// A stray error without id: log it.
		c.logf("acp stray error: %v", msg.Error)
	}
}

func (c *Client) handleNotification(msg rpcMessage) {
	if msg.Method == "session/update" {
		var params struct {
			SessionID string          `json:"sessionId"`
			Update    json.RawMessage `json:"update"`
		}
		if json.Unmarshal(msg.Params, &params) != nil || len(params.Update) == 0 {
			return
		}
		var u Update
		if err := json.Unmarshal(params.Update, &u); err != nil {
			return
		}
		u.Raw = params.Update
		u.SessionID = params.SessionID
		if c.cfg.OnUpdate != nil {
			c.cfg.OnUpdate(u)
		}
		return
	}
	if c.cfg.OnNotification != nil {
		c.cfg.OnNotification(msg.Method, msg.Params)
	}
}

func (c *Client) handleServerRequest(msg rpcMessage) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	switch msg.Method {
	case "session/request_permission":
		var req PermissionRequest
		if err := json.Unmarshal(msg.Params, &req); err != nil {
			c.replyError(msg.ID, -32602, "invalid session/request_permission params")
			return
		}
		req.Raw = msg.Params
		resp := PermissionResponse{Outcome: PermissionOutcome{Outcome: "cancelled"}}
		if c.cfg.OnPermission != nil {
			resp = c.cfg.OnPermission(ctx, req)
		}
		c.replyResult(msg.ID, resp)
	case "fs/read_text_file":
		if c.cfg.FSRead == nil {
			c.replyError(msg.ID, -32601, "fs/read_text_file not supported")
			return
		}
		var req FSReadRequest
		if err := json.Unmarshal(msg.Params, &req); err != nil {
			c.replyError(msg.ID, -32602, "invalid fs/read_text_file params")
			return
		}
		text, err := c.cfg.FSRead(ctx, req)
		if err != nil {
			c.replyError(msg.ID, -32000, err.Error())
			return
		}
		c.replyResult(msg.ID, map[string]interface{}{"content": text})
	case "fs/write_text_file":
		if c.cfg.FSWrite == nil {
			c.replyError(msg.ID, -32601, "fs/write_text_file not supported")
			return
		}
		var req FSWriteRequest
		if err := json.Unmarshal(msg.Params, &req); err != nil {
			c.replyError(msg.ID, -32602, "invalid fs/write_text_file params")
			return
		}
		if err := c.cfg.FSWrite(ctx, req); err != nil {
			c.replyError(msg.ID, -32000, err.Error())
			return
		}
		c.replyResult(msg.ID, nil)
	default:
		if c.cfg.OnRequest != nil {
			res, err := c.cfg.OnRequest(ctx, msg.Method, msg.Params)
			if err != nil {
				c.replyError(msg.ID, -32000, err.Error())
				return
			}
			c.replyResult(msg.ID, res)
			return
		}
		c.replyError(msg.ID, -32601, "method not supported by Aura bridge: "+msg.Method)
	}
}

func (c *Client) replyResult(id json.RawMessage, result interface{}) {
	frame := map[string]interface{}{"jsonrpc": "2.0", "id": json.RawMessage(id), "result": result}
	if result == nil {
		frame["result"] = nil
	}
	if err := c.writeJSON(frame); err != nil {
		c.logf("acp reply write: %v", err)
	}
}

func (c *Client) replyError(id json.RawMessage, code int, message string) {
	frame := map[string]interface{}{
		"jsonrpc": "2.0",
		"id":      json.RawMessage(id),
		"error":   map[string]interface{}{"code": code, "message": message},
	}
	if err := c.writeJSON(frame); err != nil {
		c.logf("acp error reply write: %v", err)
	}
}

func (c *Client) writeJSON(v interface{}) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	b = append(b, '\n')
	c.writeM.Lock()
	defer c.writeM.Unlock()
	if c.stdin == nil {
		return errors.New("acp: process not started")
	}
	_, err = c.stdin.Write(b)
	return err
}

// send writes a request without waiting.
func (c *Client) send(method string, params interface{}) (int64, chan *rpcMessage, error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return 0, nil, errors.New("acp: client closed")
	}
	if !c.started {
		c.mu.Unlock()
		return 0, nil, errors.New("acp: client not started")
	}
	c.nextID++
	id := c.nextID
	ch := make(chan *rpcMessage, 1)
	c.pending[id] = ch
	c.mu.Unlock()

	frame := map[string]interface{}{"jsonrpc": "2.0", "id": id, "method": method}
	if params != nil {
		frame["params"] = params
	}
	if err := c.writeJSON(frame); err != nil {
		c.mu.Lock()
		delete(c.pending, id)
		c.mu.Unlock()
		return 0, nil, err
	}
	return id, ch, nil
}

// request waits for a request's response or ctx cancellation. On ctx
// cancellation the pending entry is removed; callers that want the agent to
// stop work must send Cancel (Prompt does this for them).
func (c *Client) request(ctx context.Context, method string, params interface{}) (json.RawMessage, error) {
	id, ch, err := c.send(method, params)
	if err != nil {
		return nil, err
	}
	drop := func() {
		c.mu.Lock()
		delete(c.pending, id)
		c.mu.Unlock()
	}
	select {
	case msg := <-ch:
		if msg.Error != nil {
			return nil, msg.Error
		}
		return msg.Result, nil
	case <-ctx.Done():
		drop()
		return nil, ctx.Err()
	case <-c.done:
		// waitLoop already failed pending; read the queued error if any.
		select {
		case msg := <-ch:
			if msg.Error != nil {
				return nil, msg.Error
			}
			return msg.Result, nil
		default:
		}
		return nil, fmt.Errorf("acp: agent exited: %v", c.exitErr)
	}
}

// Notify sends a JSON-RPC notification (no id).
func (c *Client) Notify(method string, params interface{}) error {
	frame := map[string]interface{}{"jsonrpc": "2.0", "method": method}
	if params != nil {
		frame["params"] = params
	}
	return c.writeJSON(frame)
}

// Call is the escape hatch for methods not modelled below.
func (c *Client) Call(ctx context.Context, method string, params interface{}) (json.RawMessage, error) {
	return c.request(ctx, method, params)
}

// StartAndInitialize spawns the process if needed and performs the ACP
// initialize handshake. Safe to call multiple times: later calls return the
// cached InitializeResult without another round trip.
func (c *Client) StartAndInitialize(ctx context.Context) (*InitializeResult, error) {
	if err := c.Start(); err != nil {
		return nil, err
	}
	return c.Initialize(ctx)
}

// Initialize performs the initialize handshake (only once).
func (c *Client) Initialize(ctx context.Context) (*InitializeResult, error) {
	c.mu.Lock()
	if c.init != nil {
		res := c.init
		c.mu.Unlock()
		return res, nil
	}
	c.mu.Unlock()

	if _, ok := ctx.Deadline(); !ok {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, c.cfg.InitializeTimeout)
		defer cancel()
	}
	caps := ClientCapabilities{}
	if c.cfg.Capabilities != nil {
		caps = *c.cfg.Capabilities
	} else if c.cfg.FSRead != nil || c.cfg.FSWrite != nil {
		caps.FS = &FSCapabilities{ReadTextFile: c.cfg.FSRead != nil, WriteTextFile: c.cfg.FSWrite != nil}
	}
	params := map[string]interface{}{
		"protocolVersion":    ProtocolVersion,
		"clientCapabilities": caps,
		"clientInfo":         c.cfg.ClientInfo,
	}
	raw, err := c.request(ctx, "initialize", params)
	if err != nil {
		return nil, fmt.Errorf("acp initialize: %w", err)
	}
	var res InitializeResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return nil, fmt.Errorf("acp initialize: bad result: %w", err)
	}
	res.Raw = raw
	if res.ProtocolVersion != 0 && res.ProtocolVersion != ProtocolVersion {
		return nil, fmt.Errorf("acp initialize: unsupported protocol version %d", res.ProtocolVersion)
	}
	c.mu.Lock()
	c.init = &res
	c.mu.Unlock()
	return &res, nil
}

// Initialized reports the cached initialize result, if any.
func (c *Client) Initialized() *InitializeResult {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.init
}

// Authenticate calls the ACP authenticate method for an authMethods[].id.
func (c *Client) Authenticate(ctx context.Context, methodID string) error {
	_, err := c.request(ctx, "authenticate", map[string]interface{}{"methodId": methodID})
	return err
}

// NewSession creates a session in cwd (must be absolute).
func (c *Client) NewSession(ctx context.Context, cwd string, mcpServers []MCPServer) (string, error) {
	if mcpServers == nil {
		mcpServers = []MCPServer{}
	}
	raw, err := c.request(ctx, "session/new", map[string]interface{}{
		"cwd":        cwd,
		"mcpServers": mcpServers,
	})
	if err != nil {
		return "", err
	}
	var res struct {
		SessionID string `json:"sessionId"`
	}
	if err := json.Unmarshal(raw, &res); err != nil {
		return "", fmt.Errorf("session/new: bad result: %w", err)
	}
	if res.SessionID == "" {
		return "", errors.New("session/new: empty sessionId")
	}
	return res.SessionID, nil
}

// LoadSession replays an existing session (agent capability loadSession).
func (c *Client) LoadSession(ctx context.Context, sessionID, cwd string, mcpServers []MCPServer) (json.RawMessage, error) {
	if mcpServers == nil {
		mcpServers = []MCPServer{}
	}
	return c.request(ctx, "session/load", map[string]interface{}{
		"sessionId":  sessionID,
		"cwd":        cwd,
		"mcpServers": mcpServers,
	})
}

// ResumeSession resumes a session without replay (qwen sessionCapabilities.resume).
func (c *Client) ResumeSession(ctx context.Context, sessionID, cwd string, mcpServers []MCPServer) (json.RawMessage, error) {
	if mcpServers == nil {
		mcpServers = []MCPServer{}
	}
	return c.request(ctx, "session/resume", map[string]interface{}{
		"sessionId":  sessionID,
		"cwd":        cwd,
		"mcpServers": mcpServers,
	})
}

// Prompt sends a user prompt and waits for the turn to finish. If ctx is
// cancelled while waiting, a session/cancel notification is sent and ctx.Err()
// is returned.
func (c *Client) Prompt(ctx context.Context, sessionID string, blocks []ContentBlock) (*PromptResult, error) {
	if blocks == nil {
		blocks = []ContentBlock{}
	}
	raw, err := c.request(ctx, "session/prompt", map[string]interface{}{
		"sessionId": sessionID,
		"prompt":    blocks,
	})
	if err != nil {
		if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
			_ = c.Cancel(sessionID)
		}
		return nil, err
	}
	var res PromptResult
	if err := json.Unmarshal(raw, &res); err != nil {
		return nil, fmt.Errorf("session/prompt: bad result: %w", err)
	}
	res.Raw = raw
	return &res, nil
}

// Cancel asks the agent to stop the current turn (session/cancel notification).
func (c *Client) Cancel(sessionID string) error {
	return c.Notify("session/cancel", map[string]interface{}{"sessionId": sessionID})
}

// SetSessionMode requests a mode change (e.g. architect/ask/debug for kilo).
func (c *Client) SetSessionMode(ctx context.Context, sessionID, modeID string) (json.RawMessage, error) {
	return c.request(ctx, "session/set_mode", map[string]interface{}{
		"sessionId": sessionID,
		"modeId":    modeID,
	})
}

// SetSessionModel requests a model change.
func (c *Client) SetSessionModel(ctx context.Context, sessionID, modelID string) (json.RawMessage, error) {
	return c.request(ctx, "session/set_model", map[string]interface{}{
		"sessionId": sessionID,
		"modelId":   modelID,
	})
}

// SetSessionConfigOption requests a config option change (e.g. model/mode on ACP agents like Goose & Kilo).
func (c *Client) SetSessionConfigOption(ctx context.Context, sessionID, configID, value string) (json.RawMessage, error) {
	return c.request(ctx, "session/set_config_option", map[string]interface{}{
		"sessionId": sessionID,
		"configId":  configID,
		"value":     value,
	})
}

// Close closes stdin, gives the agent a short grace period, then kills it.
func (c *Client) Close() error {
	var err error
	c.closeOnce.Do(func() {
		c.mu.Lock()
		c.closed = true
		c.mu.Unlock()
		if c.stdin != nil {
			_ = c.stdin.Close()
		}
		select {
		case <-c.done:
		case <-time.After(2 * time.Second):
			if c.cmd != nil && c.cmd.Process != nil {
				_ = c.cmd.Process.Kill()
			}
			select {
			case <-c.done:
			case <-time.After(2 * time.Second):
				err = errors.New("acp: process did not exit after kill")
			}
		}
	})
	return err
}

// Done is closed when the agent process exits.
func (c *Client) Done() <-chan struct{} { return c.done }

// Running reports whether the process is alive and the client is not closed.
func (c *Client) Running() bool {
	select {
	case <-c.done:
		return false
	default:
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.started && !c.closed
}

// PID returns the child process id (0 before Start).
func (c *Client) PID() int {
	if c.cmd != nil && c.cmd.Process != nil {
		return c.cmd.Process.Pid
	}
	return 0
}
