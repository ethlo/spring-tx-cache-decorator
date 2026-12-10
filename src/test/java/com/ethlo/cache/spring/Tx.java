package com.ethlo.cache.spring;

/*-
 * #%L
 * spring-tx-cache-decorator
 * %%
 * Copyright (C) 2018 - 2024 Morten Haraldsen (ethlo)
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *      http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */

import java.util.function.Consumer;

import org.springframework.transaction.SavepointManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs code in real Spring-managed transactions, so the decorator is exercised through the actual
 * synchronization lifecycle (registration, suspend/resume, afterCommit, afterCompletion) instead of mocks.
 * There is no underlying resource; commit, rollback and savepoints only drive the synchronization callbacks.
 */
final class Tx
{
    private static final NoOpTransactionManager TRANSACTION_MANAGER = new NoOpTransactionManager();

    private Tx()
    {
        // Utility class
    }

    /**
     * Run in a transaction with PROPAGATION_REQUIRED, committing unless the action marks it rollback-only
     */
    static void required(final Consumer<TransactionStatus> action)
    {
        execute(TransactionDefinition.PROPAGATION_REQUIRED, action);
    }

    /**
     * Run in a transaction with PROPAGATION_REQUIRED and commit
     */
    static void commit(final Runnable action)
    {
        required(status -> action.run());
    }

    /**
     * Run in a transaction with PROPAGATION_REQUIRED and roll it back
     */
    static void rollback(final Runnable action)
    {
        required(status ->
        {
            action.run();
            status.setRollbackOnly();
        });
    }

    /**
     * Run in a new transaction, suspending the current one if any
     */
    static void requiresNew(final Consumer<TransactionStatus> action)
    {
        execute(TransactionDefinition.PROPAGATION_REQUIRES_NEW, action);
    }

    /**
     * Run without a transaction, suspending the current one if any
     */
    static void notSupported(final Runnable action)
    {
        execute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED, status -> action.run());
    }

    /**
     * Run in a nested transaction (a savepoint in the current one), committing unless the action marks it
     * rollback-only
     */
    static void nested(final Consumer<TransactionStatus> action)
    {
        execute(TransactionDefinition.PROPAGATION_NESTED, action);
    }

    static boolean isActive()
    {
        return TransactionSynchronizationManager.isSynchronizationActive();
    }

    private static void execute(final int propagation, final Consumer<TransactionStatus> action)
    {
        final TransactionTemplate template = new TransactionTemplate(TRANSACTION_MANAGER);
        template.setPropagationBehavior(propagation);
        template.executeWithoutResult(action);
    }

    private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager
    {
        private NoOpTransactionManager()
        {
            setNestedTransactionAllowed(true);
        }

        @Override
        protected Object doGetTransaction()
        {
            return new NoOpTransaction();
        }

        @Override
        protected boolean isExistingTransaction(final Object transaction)
        {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        @Override
        protected void doBegin(final Object transaction, final TransactionDefinition definition)
        {
            // No resource to begin
        }

        @Override
        protected Object doSuspend(final Object transaction)
        {
            return transaction;
        }

        @Override
        protected void doResume(final Object transaction, final Object suspendedResources)
        {
            // No resource to resume
        }

        @Override
        protected void doCommit(final DefaultTransactionStatus status)
        {
            // No resource to commit
        }

        @Override
        protected void doRollback(final DefaultTransactionStatus status)
        {
            // No resource to roll back
        }
    }

    /**
     * Transaction object whose savepoints are plain objects
     */
    private static final class NoOpTransaction implements SavepointManager
    {
        @Override
        public Object createSavepoint()
        {
            return new Object();
        }

        @Override
        public void rollbackToSavepoint(final Object savepoint)
        {
            // No resource to roll back
        }

        @Override
        public void releaseSavepoint(final Object savepoint)
        {
            // No resource to release
        }
    }
}
