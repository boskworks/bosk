package works.bosk.dereferencers;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.Map;
import works.bosk.exceptions.InvalidTypeException;

import static java.lang.invoke.MethodHandles.collectArguments;
import static java.lang.invoke.MethodHandles.permuteArguments;
import static works.bosk.ReferenceUtils.getCanonicalConstructor;
import static works.bosk.ReferenceUtils.gettersForConstructorParameters;

/**
 * Reflection facts for a raw record class.
 */
final class ClassDescriptor {
	private final Map<String, ComponentAccess> recordComponents;

	record ComponentAccess(
		Type genericType,
		MethodHandle methodHandle_get,
		MethodHandle methodHandle_with
	) {}

	ClassDescriptor(Class<?> rawClass) throws InvalidTypeException {
		Constructor<?> constructor = getCanonicalConstructor(rawClass);
		Map<String, Method> getters = gettersForConstructorParameters(rawClass);
		Map<String, ComponentAccess> result = new LinkedHashMap<>();
		for (Map.Entry<String, Method> entry : getters.entrySet()) {
			String componentName = entry.getKey();
			Method getter = entry.getValue();
			try {
				MethodHandle methodHandle_get = MethodHandles.lookup().unreflect(getter);
				MethodHandle methodHandle_with = methodHandle_with(componentName, getters, constructor);
				result.put(componentName, new ComponentAccess(getter.getGenericReturnType(), methodHandle_get, methodHandle_with));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException("Unable to access getter for " + componentName, e);
			}
		}
		this.recordComponents = result;
	}

	Map<String, ComponentAccess> recordComponents() {
		return recordComponents;
	}

	/**
	 * @return a MethodHandle implementing the {@link Dereferencer#with} operation for the given record component
	 */
	private static MethodHandle methodHandle_with(String segment, Map<String, Method> getters, Constructor<?> constructor) throws IllegalAccessException {
		MethodHandle result = MethodHandles.lookup().unreflectConstructor(constructor);
		Parameter[] parameters = constructor.getParameters();
		int[] permutation = new int[parameters.length]; // Note: all but one parameter will be left as zero
		for (int i = 0; i < parameters.length; i++) {
			Parameter p = parameters[i];
			if (segment.equals(p.getName())) {
				// This is the one parameter we just pass through
				permutation[i] = 1;
			} else {
				MethodHandle getter = MethodHandles.lookup().unreflect(getters.get(p.getName()));
				result = collectArguments(result, i, getter);
			}
		}
		MethodType resultType = MethodType.methodType(
			constructor.getDeclaringClass(),
			constructor.getDeclaringClass(),
			getters.get(segment).getReturnType());
		return permuteArguments(result, resultType, permutation);
	}
}
