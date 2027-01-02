package works.bosk;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.NonNull;
import works.bosk.annotations.ReferencePath;
import works.bosk.bytecode.Currier;
import works.bosk.bytecode.GeneratedClass;
import works.bosk.exceptions.InvalidTypeException;

import static java.lang.classfile.TypeKind.REFERENCE;
import static java.lang.reflect.AccessFlag.PUBLIC;
import static works.bosk.ReferenceUtils.parameterType;
import static works.bosk.ReferenceUtils.rawClass;
import static works.bosk.bytecode.Codegen.invoke;
import static works.bosk.bytecode.Codegen.lineInfo;
import static works.bosk.bytecode.GeneratedClass.here;

final class ReferenceBuilder {
	private final Map<String, Path> declaredPaths = new ConcurrentHashMap<>();
	private final Map<DeclaredPathKey, Path> declaredPathPrefixes = new ConcurrentHashMap<>();

	private record DeclaredPathKey(Path prefix, String segment) {}

	@SuppressWarnings({"unchecked","rawtypes"})
	<T> T buildReferences(Class<T> refsClass, RootReference<?> rootReference) throws InvalidTypeException {
		if (refsClass.getTypeParameters().length >= 1) {
			throw new InvalidTypeException(refsClass.getSimpleName()
				+ " has type parameters, so its Reference types can't be resolved; use a class without type parameters");
		}
		List<MethodBinding> bindings = new ArrayList<>();
		for (Method method: refsClass.getDeclaredMethods()) { // TODO: Inherited methods
			ReferencePath referencePath = method.getAnnotation(ReferencePath.class);
			if (referencePath == null) {
				throw new InvalidTypeException("Missing " + ReferencePath.class.getSimpleName() + " annotation on " + methodName(method));
			}
			Type returnType = method.getGenericReturnType();
			Class<?> returnClass = rawClass(returnType);
			if (!Reference.class.isAssignableFrom(returnClass)) {
				throw new InvalidTypeException("Expected " + methodName(method) + " to return a Reference");
			}
			Type targetType = parameterType(returnType, Reference.class, 0);
			Reference<?> result;
			try {
				Path path = declaredPath(referencePath.value());
				if (returnClass.equals(CatalogReference.class)) {
					Type entryType = parameterType(returnType, CatalogReference.class, 0);
					result = rootReference.thenCatalog((Class) rawClass(entryType), path);
				} else if (returnClass.equals(ListingReference.class)) {
					Type entryType = parameterType(returnType, ListingReference.class, 0);
					result = rootReference.thenListing((Class) rawClass(entryType), path);
				} else if (returnClass.equals(SideTableReference.class)) {
					Type keyType = parameterType(returnType, SideTableReference.class, 0);
					Type valueType = parameterType(returnType, SideTableReference.class, 1);
					result = rootReference.thenSideTable((Class) rawClass(keyType), (Class) rawClass(valueType), path);
				} else {
					result = rootReference.then(rawClass(targetType), path);
				}
			} catch (InvalidTypeException e) {
				// Add some troubleshooting info for the user
				throw new InvalidTypeException("Reference type mismatch on " + methodName(method) + ": " + e.getMessage(), e);
			}
			Parameter[] parameters = method.getParameters();
			for (int parameterIndex = 0; parameterIndex < parameters.length; parameterIndex++) {
				Parameter p = parameters[parameterIndex];
				if (isIdentifierArrayParameter(p)) {
					if (parameterIndex < parameters.length - 1) {
						throw new InvalidTypeException("Identifier array parameter must be last on " + methodName(method));
					}
				} else if (!isIdentifierParameter(p)
					&& !BindingEnvironment.class.isAssignableFrom(p.getType())) {
					throw new InvalidTypeException("Unexpected parameter type " + p.getType().getSimpleName() + " on " + methodName(method));
				}
			}
			bindings.add(new MethodBinding(method, result));
		}
		StackWalker.StackFrame origin = here();
		Currier currier = new Currier();
		return GeneratedClass.instantiate(
			"REFS_" + refsClass.getSimpleName(),
			refsClass,
			refsClass.getClassLoader(),
			origin,
			currier,
			cb -> {
				for (MethodBinding binding: bindings) {
					Method method = binding.method();
					cb.withMethodBody(method.getName(), GeneratedClass.mtd(method.getReturnType(), method.getParameterTypes()), PUBLIC.mask(), codeBuilder -> {
						lineInfo(codeBuilder, origin);
						currier.pushCurried(codeBuilder, method.getName(), binding.result(), Reference.class);
						Parameter[] parameters = method.getParameters();
						int parameterIndex = 0;
						while (parameterIndex < parameters.length) {
							Parameter p = parameters[parameterIndex];
							if (isIdentifierParameter(p)) {
								// Bind adjacent Identifier parameters in one call
								// so binding copies each path node once.
								int runStart = parameterIndex;
								while (parameterIndex < parameters.length
									&& isIdentifierParameter(parameters[parameterIndex])) {
									parameterIndex++;
								}
								int runLength = parameterIndex - runStart;
								if (runLength == 1) {
									// A single identifier uses the direct overload
									// and avoids a one-element array.
									codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(runStart));
									invoke(codeBuilder, REFERENCE_BOUND_TO_ID);
								} else {
									codeBuilder.loadConstant(runLength);
									codeBuilder.anewarray(GeneratedClass.cd(Identifier.class));
									for (int i = 0; i < runLength; i++) {
										codeBuilder.dup();
										codeBuilder.loadConstant(i);
										codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(runStart + i));
										codeBuilder.aastore();
									}
									invoke(codeBuilder, REFERENCE_BOUND_TO_ARRAY);
								}
							} else if (isIdentifierArrayParameter(p)) {
								assert parameterIndex == parameters.length - 1;
								codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(parameterIndex));
								parameterIndex++;
								invoke(codeBuilder, REFERENCE_BOUND_TO_ARRAY);
							} else if (BindingEnvironment.class.isAssignableFrom(p.getType())) {
								codeBuilder.loadLocal(REFERENCE, codeBuilder.parameterSlot(parameterIndex));
								parameterIndex++;
								invoke(codeBuilder, REFERENCE_BOUND_BY);
							} else {
								// Should have been rejected in the validation loop above
								throw new AssertionError("Unexpected parameter type " + p.getType().getSimpleName() + " on " + methodName(method));
							}
						}
						codeBuilder.areturn();
					});
				}
			});
	}

	private Path declaredPath(String pathString) {
		return declaredPaths.computeIfAbsent(pathString, this::internDeclaredPath);
	}

	private Path internDeclaredPath(String pathString) {
		Path result = Path.empty();
		for (String segment : Path.segmentsFromParameterized(pathString)) {
			result = internedThen(result, segment);
		}
		return result;
	}

	private Path internedThen(Path prefix, String segment) {
		return declaredPathPrefixes.computeIfAbsent(new DeclaredPathKey(prefix, segment), _ -> prefix.then(segment));
	}

	private record MethodBinding(Method method, Reference<?> result) { }

	@NonNull
	private static String methodName(Method method) {
		return method.getDeclaringClass().getSimpleName() + "." + method.getName();
	}

	private static boolean isIdentifierParameter(Parameter p) {
		return Identifier.class.isAssignableFrom(p.getType());
	}

	private static boolean isIdentifierArrayParameter(Parameter p) {
		return Identifier[].class.isAssignableFrom(p.getType());
	}

	static final Method REFERENCE_BOUND_TO_ARRAY;
	static final Method REFERENCE_BOUND_TO_ID;
	static final Method REFERENCE_BOUND_BY;

	static {
		try {
			REFERENCE_BOUND_TO_ARRAY = Reference.class.getDeclaredMethod("boundTo", Identifier[].class);
			REFERENCE_BOUND_TO_ID = Reference.class.getDeclaredMethod("boundTo", Identifier.class);
			REFERENCE_BOUND_BY = Reference.class.getDeclaredMethod("boundBy", BindingEnvironment.class);
		} catch (NoSuchMethodException e) {
			throw new AssertionError(e);
		}
	}

}
