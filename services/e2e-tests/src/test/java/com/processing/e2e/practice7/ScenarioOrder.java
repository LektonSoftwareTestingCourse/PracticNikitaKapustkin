package com.processing.e2e.practice7;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.testng.IMethodInstance;
import org.testng.IMethodInterceptor;
import org.testng.ITestContext;

public class ScenarioOrder implements IMethodInterceptor {
    @Override
    public List<IMethodInstance> intercept(List<IMethodInstance> methods, ITestContext context) {
        List<IMethodInstance> ordered = new ArrayList<>(methods);
        ordered.sort(Comparator.comparing(method -> method.getMethod().getMethodName()));
        Collections.shuffle(ordered, new Random(Long.getLong("e2e.seed", 7L)));
        return ordered;
    }
}
