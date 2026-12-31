package works.bosk.dereferencers;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

import static java.lang.invoke.MethodHandles.collectArguments;
import static java.lang.invoke.MethodHandles.permuteArguments;
import static works.bosk.ReferenceUtils.getCanonicalConstructor;

/**
 * Reflection facts for a raw record class.
 */
final class ClassDescriptor {
	private final List<ComponentAccess> recordComponents;

	record ComponentAccess(
		String name,
		Type genericType,
		MethodHandle methodHandle_get,
		MethodHandle methodHandle_with
	) {}

	ClassDescriptor(Class<?> rawClass) {
		assert Record.class.isAssignableFrom(rawClass): rawClass.getSimpleName() + " must be a record";
		Constructor<?> constructor = getCanonicalConstructor(rawClass);
		RecordComponent[] components = rawClass.getRecordComponents();
		List<ComponentAccess> result = new ArrayList<>();
		for (int i = 0; i < components.length; i++) {
			RecordComponent component = components[i];
			Method accessor = component.getAccessor();
			try {
				MethodHandle methodHandle_get = MethodHandles.lookup().unreflect(accessor);
				MethodHandle methodHandle_with = methodHandle_with(i, accessor, constructor, components);
				result.add(new ComponentAccess(component.getName(), component.getGenericType(), methodHandle_get, methodHandle_with));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException("Unable to access record component " + component.getName(), e);
			}
		}
		this.recordComponents = List.copyOf(result);
	}

	List<ComponentAccess> recordComponents() {
		return recordComponents;
	}

	ComponentAccess recordComponent(String name) {
		for (ComponentAccess component : recordComponents) {
			if (component.name().equals(name)) {
				return component;
			}
		}
		return null;
	}

	/**
	 * @return a MethodHandle implementing the {@link Dereferencer#with} operation for the given record component
	 */
	private static MethodHandle methodHandle_with(int replacedIndex, Method replacedAccessor, Constructor<?> constructor, RecordComponent[] components) throws IllegalAccessException {
		MethodHandle result = MethodHandles.lookup().unreflectConstructor(constructor);
		int[] permutation = new int[components.length]; // Note: all but one parameter will be left as zero
		for (int i = 0; i < components.length; i++) {
			if (i == replacedIndex) {
				// This is the one parameter we just pass through
				permutation[i] = 1;
			} else {
				MethodHandle accessor = MethodHandles.lookup().unreflect(components[i].getAccessor());
				result = collectArguments(result, i, accessor);
			}
		}
		MethodType resultType = MethodType.methodType(
			constructor.getDeclaringClass(),
			constructor.getDeclaringClass(),
			replacedAccessor.getReturnType());
		return permuteArguments(result, resultType, permutation);
	}
}
