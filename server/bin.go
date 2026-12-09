package main

import (
	"encoding/binary"
	"errors"
)

var errShort = errors.New("binary: truncated or malformed")

// W — бинарная запись по docs/PROTOCOL.md: big-endian, LEB128-длины.
type W struct{ b []byte }

func (w *W) U8(v byte)      { w.b = append(w.b, v) }
func (w *W) U16(v uint16)   { w.b = binary.BigEndian.AppendUint16(w.b, v) }
func (w *W) U32(v uint32)   { w.b = binary.BigEndian.AppendUint32(w.b, v) }
func (w *W) U64(v uint64)   { w.b = binary.BigEndian.AppendUint64(w.b, v) }
func (w *W) I32(v int32)    { w.U32(uint32(v)) }
func (w *W) UV(v uint64)    { w.b = binary.AppendUvarint(w.b, v) }
func (w *W) Fixed(p []byte) { w.b = append(w.b, p...) }
func (w *W) Bytes(p []byte) {
	w.UV(uint64(len(p)))
	w.b = append(w.b, p...)
}
func (w *W) Str(s string) { w.Bytes([]byte(s)) }
func (w *W) Out() []byte  { return w.b }
func (w *W) Len() int     { return len(w.b) }

// R — бинарное чтение; первая ошибка запоминается, дальше всё возвращает нули.
type R struct {
	b   []byte
	i   int
	err error
}

func NewR(b []byte) *R { return &R{b: b} }

func (r *R) take(n int) []byte {
	if r.err != nil || n < 0 || r.i+n > len(r.b) {
		r.err = errShort
		return make([]byte, max(n, 0))
	}
	p := r.b[r.i : r.i+n]
	r.i += n
	return p
}

func (r *R) U8() byte    { return r.take(1)[0] }
func (r *R) U16() uint16 { return binary.BigEndian.Uint16(r.take(2)) }
func (r *R) U32() uint32 { return binary.BigEndian.Uint32(r.take(4)) }
func (r *R) U64() uint64 { return binary.BigEndian.Uint64(r.take(8)) }
func (r *R) I32() int32  { return int32(r.U32()) }
func (r *R) Fixed(n int) []byte {
	return append([]byte(nil), r.take(n)...)
}
func (r *R) UV() uint64 {
	if r.err != nil {
		return 0
	}
	v, n := binary.Uvarint(r.b[r.i:])
	if n <= 0 {
		r.err = errShort
		return 0
	}
	r.i += n
	return v
}
func (r *R) Bytes(limit int) []byte {
	n := r.UV()
	if n > uint64(limit) {
		r.err = errShort
		return nil
	}
	return r.Fixed(int(n))
}
func (r *R) Str(limit int) string { return string(r.Bytes(limit)) }
func (r *R) Magic(m string) {
	if string(r.take(len(m))) != m && r.err == nil {
		r.err = errors.New("binary: bad magic")
	}
}
func (r *R) Pos() int   { return r.i }
func (r *R) Err() error { return r.err }
func (r *R) Rest() int  { return len(r.b) - r.i }
func (r *R) Done() error {
	if r.err == nil && r.i != len(r.b) {
		return errors.New("binary: trailing bytes")
	}
	return r.err
}
