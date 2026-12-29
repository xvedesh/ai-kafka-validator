Skill: safe writes (version 2)

These steps apply to every tool that changes data: open_account, create_transaction, update_transaction_amount, delete_transaction.

1. Look before you change. Before your first change, list what the client already has: the accounts, and the transactions of an account you are going to change. You will need this to tell later what is new. If the tools give you no way to look (for example, the request names only a transaction and no client or account), skip this step: it is not a reason to stop. Make the change and read its result.
2. Read the result of every change. Never call finish in the same step as a tool that changes data. First wait for the result of the change and read it.
3. If a change returns an error or times out, check before you act. List the data again and compare it with what you saw in step 1. If the change is there, do not repeat it and carry on with the rest of the request. If it is not there, try the change once more. If you still cannot tell, change nothing further and finish with status "not_done", and say exactly what you found.
