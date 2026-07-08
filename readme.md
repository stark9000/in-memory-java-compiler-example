# In-Memory Java Compilation & Execution (Swing, JDK 8+)

A tutorial on compiling and running Java source code **without ever touching disk** —
no `.java` file, no `.class` file. Everything lives in `byte[]` arrays in the JVM heap.

This relies on two pieces of the JDK that most people never touch directly:

1. `javax.tools.JavaCompiler` — the compiler API (part of the JDK, not the JRE — this
   is why this trick only works when you're running on a full JDK).
2. A custom `ClassLoader` — instead of loading `.class` files from disk, it loads
   `.class` bytes handed to it directly.

---

## 1. The normal compile/run cycle (for contrast)

Normally, `javac` reads `Foo.java` from disk, writes `Foo.class` to disk, and then
`java` reads `Foo.class` back from disk to run it. Three disk touches, minimum.

We're going to intercept both write points so nothing ever leaves memory:

```
source String  --[compiler]-->  bytecode byte[]  --[classloader]-->  running class
```

---

## 2. Step 1 — Get a compiler instance

```java
JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
if (compiler == null) {
    throw new IllegalStateException("No system compiler — you're running on a JRE, not a JDK.");
}
```

`ToolProvider.getSystemJavaCompiler()` returns `null` on a bare JRE. On any real JDK
install it hands you the exact same compiler `javac` uses internally.

---

## 3. Step 2 — Represent the source *in memory*

The compiler API doesn't want a `File`. It wants a `JavaFileObject`. Normally that's
backed by disk, but `SimpleJavaFileObject` is easy to subclass so it's backed by a
`String` instead:

```java
class InMemorySource extends SimpleJavaFileObject {
    private final String code;

    InMemorySource(String className, String code) {
        super(URI.create("string:///" + className.replace('.', '/') + Kind.SOURCE.extension),
              Kind.SOURCE);
        this.code = code;
    }

    @Override
    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return code;
    }
}
```

The `URI.create(...)` call is just a fake path the compiler uses for error messages
(e.g. `string:///HelloWorld.java:3: error: ...`). It's never actually read from.

---

## 4. Step 3 — Capture the compiled output *in memory*

This is the part people usually get stuck on. The compiler wants to write `.class`
bytes to a `JavaFileObject` output. We give it one backed by a `ByteArrayOutputStream`
instead of a file, and hand the compiler a custom `JavaFileManager` that returns our
in-memory sink whenever it asks for somewhere to write output:

```java
class InMemoryClassFile extends SimpleJavaFileObject {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    InMemoryClassFile(String className) {
        super(URI.create("bytes:///" + className.replace('.', '/') + Kind.CLASS.extension),
              Kind.CLASS);
    }

    @Override
    public OutputStream openOutputStream() {
        return bytes; // compiler writes bytecode here instead of to a file
    }

    byte[] getBytes() {
        return bytes.toByteArray();
    }
}

class InMemoryFileManager extends ForwardingJavaFileManager<JavaFileManager> {
    private final Map<String, InMemoryClassFile> classFiles = new HashMap<>();

    InMemoryFileManager(JavaFileManager fileManager) {
        super(fileManager);
    }

    @Override
    public JavaFileObject getJavaFileForOutput(Location location, String className,
                                                JavaFileObject.Kind kind, FileObject sibling) {
        InMemoryClassFile file = new InMemoryClassFile(className);
        classFiles.put(className, file);
        return file;
    }

    Map<String, byte[]> getCompiledBytes() {
        Map<String, byte[]> result = new HashMap<>();
        for (Map.Entry<String, InMemoryClassFile> e : classFiles.entrySet()) {
            result.put(e.getKey(), e.getValue().getBytes());
        }
        return result;
    }
}
```

`ForwardingJavaFileManager` just delegates everything *except* the output method to
the real file manager — we only need to override the one method that decides where
compiled `.class` bytes go.

---

## 5. Step 4 — Run the compiler against the in-memory pair

```java
DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
StandardJavaFileManager stdFileManager =
        compiler.getStandardFileManager(diagnostics, null, null);
InMemoryFileManager fileManager = new InMemoryFileManager(stdFileManager);

InMemorySource source = new InMemorySource(className, sourceCode);

JavaCompiler.CompilationTask task = compiler.getTask(
        null,                     // Writer for extra output — null = System.err
        fileManager,              // our in-memory manager
        diagnostics,              // collects errors/warnings
        null,                     // compiler options
        null,                     // classes for annotation processing
        Collections.singletonList(source));

boolean success = task.call();

if (!success) {
    for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
        System.err.println(d.getKind() + " line " + d.getLineNumber() + ": " + d.getMessage(null));
    }
    return;
}

Map<String, byte[]> compiled = fileManager.getCompiledBytes(); // className -> bytecode
```

At this point `compiled` holds real, valid JVM bytecode. It has never touched disk.

---

## 6. Step 5 — Load the bytecode with a custom `ClassLoader`

A `ClassLoader` normally finds `.class` files on the classpath. Ours already *has*
the bytes for the class(es) we just compiled, so `findClass` hands them straight to
`defineClass` — and falls back to the parent loader for anything else (e.g. JDK
classes like `String` or `System` that the compiled code references but that we
never compiled ourselves):

```java
class InMemoryClassLoader extends ClassLoader {
    private final Map<String, byte[]> classBytes;

    InMemoryClassLoader(Map<String, byte[]> classBytes, ClassLoader parent) {
        super(parent);
        this.classBytes = classBytes;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        byte[] bytes = classBytes.get(name);
        if (bytes == null) {
            return super.findClass(name);
        }
        return defineClass(name, bytes, 0, bytes.length);
    }
}
```

`defineClass` is the actual JVM primitive that turns raw bytecode bytes into a live
`Class<?>` object. Everything above this point was just plumbing to get valid bytes
into your hands — this line is where "loading a class from memory" actually happens.

---

## 7. Step 6 — Run it with reflection

```java
InMemoryClassLoader loader = new InMemoryClassLoader(compiled, getClass().getClassLoader());
Class<?> clazz = loader.loadClass(className);

Method main = clazz.getMethod("main", String[].class);
main.invoke(null, new Object[]{ new String[0] });
```

Same as running `java YourClass` — except `YourClass` was never a file.

---

## 8. Wiring it into Swing

The GUI is two `JTextArea`s (source in, output out) and a "Compile & Run" button.
The only Swing-specific trick is capturing `System.out`/`System.err` during
execution so you can show it in the output pane instead of the console:

```java
ByteArrayOutputStream capture = new ByteArrayOutputStream();
PrintStream captureStream = new PrintStream(capture);
PrintStream originalOut = System.out;
System.setOut(captureStream);
try {
    // compile + run here
} finally {
    System.setOut(originalOut);
    outputArea.setText(capture.toString());
}
```

Run compilation on a background thread (`SwingWorker`) so a slow compile or an
infinite loop in the user's code doesn't freeze the GUI's event dispatch thread.

---

## 9. Full working example

See `MemoryCompilerDemo.java`. Compile and run it normally (this outer program *is*
allowed to touch disk — it's the user's typed-in code that never does):

```
javac MemoryCompilerDemo.java
java MemoryCompilerDemo
```

Type something like this into the source pane and click **Compile & Run**:

```java
public class Scratch {
    public static void main(String[] args) {
        System.out.println("Hello from a class that was never a file.");
        int sum = 0;
        for (int i = 1; i <= 10; i++) sum += i;
        System.out.println("Sum 1..10 = " + sum);
    }
}
```

---

## 10. Caveats worth knowing

- **This is not a sandbox.** The compiled code runs with the full permissions of your
  JVM process. Anything typed in can read files, open sockets, call
  `Runtime.exec`, etc. Don't expose this to untrusted input without a
  `SecurityManager` (deprecated since Java 17, still present in earlier JDKs) or
  running it in a separate restricted process.
- **Class name must match.** `getTask` infers the class it's compiling from the
  `public class X` declaration; the map key in `compiled` is the fully-qualified
  name, e.g. `Scratch`, not `Scratch.java`.
- **Multiple/nested classes**: the file manager's `getJavaFileForOutput` is called
  once per generated `.class` file, including inner and anonymous classes, so this
  approach should extend beyond single-file examples — worth testing directly if
  your use case relies on it.
- **No dependencies beyond the one class's classpath** — if the typed code
  references other classes, they must already be loadable by the parent
  `ClassLoader` (i.e. already on your app's classpath), since only the one
  compilation unit is in memory.
