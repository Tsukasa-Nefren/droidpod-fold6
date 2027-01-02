package main

import (
	"errors"
	"math"
	"math/big"
	"reflect"

	"github.com/dop251/goja"
	"github.com/dop251/goja/ast"
	"github.com/dop251/goja/parser"
	"github.com/dop251/goja/token"
)

// maxFoldWork bounds what the engine works out while it prepares a script, in steps of some 10 to 20 ns on a computer.
// Nothing stops it there: the time limit, a cancelled request and a pause end a running script only.
const maxFoldWork = 1 << 24

var errScriptTooComplex = errors.New("the script holds constant calculations that are too large to prepare. Shorten long chains of operators, and keep the numbers of ** and << small")

// compileScript turns code into a program the engine can run. It looks at the calculations between constants first, since
// the engine does those here and not when the script runs.
//
// Code that a script evaluates itself is not covered: the engine compiles that in one step of the run and offers no place
// to look at it first.
func compileScript(code string) (*goja.Program, error) {
	// Source maps are off for the script and for anything it evaluates: with them on, a "//# sourceMappingURL=" comment
	// makes the parser read that path from the phone's storage.
	tree, err := goja.Parse(scriptSource, code, parser.WithDisableSourceMaps)
	if err != nil {
		return nil, err
	}
	// Written this way round, a result that is no number is too much as well.
	if !(foldWork(tree) <= maxFoldWork) {
		return nil, errScriptTooComplex
	}
	return goja.CompileAST(tree, false)
}

// foldWork is how many steps the engine takes for the constants of a script, or more.
func foldWork(tree *ast.Program) float64 {
	work := 0.0
	for _, s := range tree.Body {
		f := foldOf(s)
		work += f.built + f.emitted()
	}
	return work
}

// fold is what the engine does with one expression while it compiles.
//
// It asks whether the expression is constant, and works out one that is, on its way to the code of what is around it. It
// may do both for the same part again and again, so what counts is not how long the code is. The fields follow goja's
// compiler_expr.go (constant, emitGetter, evalConst): look there again when its version changes.
type fold struct {
	constant bool
	literal  bool
	throws   bool    // it may end in an error, whatever is known of its value: the engine takes that for a constant
	ask      float64 // steps to tell whether it is constant
	code     float64 // steps to make its code
	built    float64 // steps once before that, also where its code is never made (checkConstantString)

	// What is known of a constant's value.
	truth   known
	nullish known
	big     bool     // it may be a BigInt
	words   float64  // how long a BigInt or a string is at most, in 64 bits
	most    float64  // how far a BigInt is from 0 at most
	value   *big.Int // the BigInt itself, unless it ends in an error. nil where it is not known or longer than foldExact
}

type known uint8

const (
	unknown known = iota
	yes
	no
)

func knownAs(b bool) known {
	if b {
		return yes
	}
	return no
}

// foldStart is what it takes to work out a constant besides its parts, and foldThrow what an error takes besides that.
const foldStart, foldThrow = 8, 64

// foldExact is how many bits of a BigInt the estimate works with. It has to know small ones, and their sign: 1n ** x is no
// work, and x >> -y is a shift to the left.
const foldExact = 1024

// exactly is f with the value v, if that is known and short enough to keep.
func (f fold) exactly(v *big.Int) fold {
	f.value = nil
	if v != nil && v.BitLen() <= foldExact {
		f.value = v
		f.words = float64(v.BitLen()/64 + 1)
		f.most, _ = new(big.Float).SetInt(new(big.Int).Abs(v)).Float64()
	}
	return f
}

// valued is the steps to work out a constant.
func (f fold) valued() float64 {
	if f.literal {
		return 1
	}
	return foldStart + f.code
}

// emitted is the steps for its part in the code of what holds it.
func (f fold) emitted() float64 {
	if f.constant {
		return f.ask + f.valued()
	}
	return f.ask + f.code
}

func foldOf(n ast.Node) fold {
	switch n := n.(type) {
	case *ast.NumberLiteral:
		f := fold{constant: true, literal: true, ask: 1, code: 1, nullish: no, words: 1}
		switch v := n.Value.(type) {
		case *big.Int:
			f.big = true
			f.words = float64(v.BitLen()/64 + 1)
			f.most, _ = new(big.Float).SetInt(v).Float64()
			f.truth = knownAs(v.Sign() != 0)
			f = f.exactly(v)
		case int64:
			f.truth = knownAs(v != 0)
		}
		return f
	case *ast.StringLiteral:
		return fold{constant: true, literal: true, ask: 1, code: 1, nullish: no, truth: knownAs(len(n.Value) > 0), words: float64(len(n.Value)/8 + 1)}
	case *ast.BooleanLiteral:
		return fold{constant: true, literal: true, ask: 1, code: 1, nullish: no, truth: knownAs(n.Value), words: 1}
	case *ast.NullLiteral:
		return fold{constant: true, literal: true, ask: 1, code: 1, nullish: yes, truth: no, words: 1}
	case *ast.BracketExpression:
		x, key := foldOf(n.Left), foldOf(n.Member)
		return fold{ask: 1, code: 1 + x.ask + x.emitted() + key.ask + key.emitted(), built: x.built + key.built + key.emitted()}
	case *ast.UnaryExpression:
		return foldUnary(n.Operator, foldOf(n.Operand))
	case *ast.BinaryExpression:
		left, right := foldOf(n.Left), foldOf(n.Right)
		switch n.Operator {
		case token.LOGICAL_OR, token.LOGICAL_AND, token.COALESCE:
			return foldLogical(n.Operator, left, right)
		}
		return foldBinary(n.Operator, left, right)
	}
	code, built := foldParts(reflect.ValueOf(n))
	return fold{ask: 1, code: 1 + code, built: built}
}

// foldParts adds up what is inside a node that is no constant itself. goja has no walker for its tree.
func foldParts(v reflect.Value) (work, built float64) {
	add := func(v reflect.Value) {
		w, b := foldParts(v)
		work, built = work+w, built+b
	}
	switch v.Kind() {
	case reflect.Interface, reflect.Pointer:
		if v.IsNil() {
			break
		}
		if n, ok := v.Interface().(ast.Node); ok && v.Kind() == reflect.Interface {
			// The engine asks a few of its parts twice: a[1+1], {[1+1]: 0}.
			f := foldOf(n)
			return f.emitted() + f.ask, f.built
		}
		return foldParts(v.Elem())
	case reflect.Slice:
		// A DeclarationList repeats what the body holds.
		if v.Type() == reflect.TypeFor[[]*ast.VariableDeclaration]() {
			break
		}
		for i := range v.Len() {
			add(v.Index(i))
		}
	case reflect.Struct:
		for i := range v.NumField() {
			add(v.Field(i))
		}
	}
	return work, built
}

func foldUnary(op token.Token, x fold) fold {
	f := fold{constant: x.constant, throws: x.throws, ask: 1 + x.ask, code: 1 + x.code, built: x.built, nullish: no, words: 1}
	switch op {
	case token.NOT:
		switch x.truth {
		case yes:
			f.truth = no
		case no:
			f.truth = yes
		}
		return f
	case token.TYPEOF:
		f.truth = yes
		return f
	case token.VOID:
		f.code = 1 + x.emitted()
		f.truth, f.nullish = no, yes
		return f
	case token.MINUS, token.PLUS:
		f.code = 1 + x.emitted()
		f.truth = unknown
		if op == token.PLUS && x.big {
			f.throws = true
			f.code += foldThrow
		}
	}
	f.big, f.words, f.most = x.big, x.words+1, x.most+1
	if x.value != nil {
		switch op {
		case token.MINUS:
			return f.exactly(new(big.Int).Neg(x.value))
		case token.BITWISE_NOT:
			return f.exactly(new(big.Int).Not(x.value))
		}
	}
	return f
}

func foldLogical(op token.Token, left, right fold) fold {
	if !left.constant {
		kept := left.emitted()
		if op == token.LOGICAL_AND {
			kept = left.code
		}
		return fold{ask: 1 + left.ask, code: 1 + left.ask + kept + right.emitted(), built: left.built + right.built}
	}
	// ends says whether the left side is the result, so that the right one never counts.
	ends := unknown
	switch op {
	case token.LOGICAL_OR:
		ends = left.truth
	case token.LOGICAL_AND:
		if left.truth != unknown {
			ends = knownAs(left.truth == no)
		}
	case token.COALESCE:
		if left.nullish != unknown {
			ends = knownAs(left.nullish == no)
		}
	}
	f := fold{constant: ends != no || right.constant || left.throws, throws: left.throws, ask: 1 + left.ask + left.valued(),
		code: 1 + left.ask + left.valued(), built: left.built + right.built}
	if ends != yes {
		f.throws = f.throws || right.throws
		f.ask += right.ask
		f.code += right.emitted()
	}
	switch ends {
	case yes:
		f.truth, f.nullish, f.big, f.words, f.most, f.value = left.truth, left.nullish, left.big, left.words, left.most, left.value
	case no:
		f.truth, f.nullish, f.big, f.words, f.most, f.value = right.truth, right.nullish, right.big, right.words, right.most, right.value
	default:
		f.big, f.words, f.most = left.big || right.big, max(left.words, right.words), max(left.most, right.most)
	}
	return f
}

func foldBinary(op token.Token, left, right fold) fold {
	f := fold{constant: left.constant && right.constant, ask: 1 + left.ask, code: 1 + left.emitted() + right.emitted(),
		built: left.built + right.built, nullish: no, words: 1}
	if left.constant {
		f.ask += right.ask
	}
	if !f.constant {
		return f
	}
	f.big = left.big || right.big
	f.throws = left.throws || right.throws
	if f.big || op == token.IN || op == token.INSTANCEOF {
		// A BigInt with a number, a division by 0n, a negative exponent.
		f.throws = true
		f.code += foldThrow
	}
	words := left.words + right.words
	switch op {
	case token.PLUS, token.MINUS:
		f.words, f.most = words, left.most+right.most
	case token.MULTIPLY:
		f.words = words
		if left.most != 0 && right.most != 0 {
			f.most = left.most * right.most
		}
	case token.EXPONENT:
		if right.value != nil && right.value.Sign() < 0 {
			// An error, whatever the size.
		} else if f.big && (left.most < 2 || right.most == 0) {
			f.most = 1 // 0, 1 and -1 stay as short as they are, and x ** 0n is 1
		} else if f.big {
			bits := min(64*left.words, math.Log2(left.most)+1)
			f.words, f.most = bits*right.most/64+1, math.Pow(left.most, right.most)
		}
	case token.SHIFT_LEFT, token.SHIFT_RIGHT:
		if f.big && left.most == 0 {
			f.most = 0 // 0 stays 0, however far
		} else if f.big {
			longer := right.most
			if n := right.value; n != nil && (op == token.SHIFT_RIGHT) == (n.Sign() > 0) {
				longer = 0 // to the right. A shift by less than 0 goes the other way
			}
			f.words, f.most = left.words+longer/64, left.most*math.Exp2(longer)
		}
	case token.SLASH, token.REMAINDER, token.AND, token.OR, token.EXCLUSIVE_OR:
		if f.big {
			f.words, f.most = words, 2*max(left.most, right.most)+1
		}
	case token.LESS, token.GREATER, token.LESS_OR_EQUAL, token.GREATER_OR_EQUAL, token.EQUAL, token.NOT_EQUAL,
		token.STRICT_EQUAL, token.STRICT_NOT_EQUAL:
		f.big = false
	}
	if left.value != nil && right.value != nil {
		f = f.exactly(workedOut(op, left.value, right.value))
	}
	if left.big || right.big {
		// Multiplying, dividing and turning into text take about the square of the length.
		f.code += (words + f.words) * (words + f.words) / 64
	} else {
		f.code += words / 8
	}
	return f
}

// workedOut is x op y, or nil where that is no BigInt, an error, or longer than foldExact.
func workedOut(op token.Token, x, y *big.Int) *big.Int {
	v := new(big.Int)
	switch op {
	case token.PLUS:
		return v.Add(x, y)
	case token.MINUS:
		return v.Sub(x, y)
	case token.MULTIPLY:
		return v.Mul(x, y)
	case token.SLASH, token.REMAINDER:
		if y.Sign() == 0 {
			return nil
		}
		if op == token.SLASH {
			return v.Quo(x, y)
		}
		return v.Rem(x, y)
	case token.AND:
		return v.And(x, y)
	case token.OR:
		return v.Or(x, y)
	case token.EXCLUSIVE_OR:
		return v.Xor(x, y)
	case token.EXPONENT:
		// Works out nothing longer than twice foldExact. 0, 1 and -1 have one bit at most.
		if y.Sign() < 0 || x.BitLen() > 1 && (!y.IsInt64() || y.Int64() > int64(foldExact/(x.BitLen()-1))) {
			return nil
		}
		return v.Exp(x, y, nil)
	case token.SHIFT_LEFT, token.SHIFT_RIGHT:
		n := new(big.Int).Set(y)
		if op == token.SHIFT_RIGHT {
			n.Neg(n)
		}
		switch {
		case x.Sign() == 0:
			return v
		case n.Sign() > 0 && (!n.IsInt64() || n.Int64() > foldExact):
			return nil
		case n.Sign() > 0:
			return v.Lsh(x, uint(n.Int64()))
		case n.BitLen() > 31: // more than x is long
			return v.Rsh(x, math.MaxInt32)
		}
		return v.Rsh(x, uint(-n.Int64()))
	}
	return nil
}
