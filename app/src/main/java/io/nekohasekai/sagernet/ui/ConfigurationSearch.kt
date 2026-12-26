package io.nekohasekai.sagernet.ui

import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.SearchView

/**
 * 管理配置页搜索框的收起和分组列表的过滤。
 * 返回键回调会捕获 [SearchView]。视图销毁时回调会注销，但 [searchViewBackCallback] 仍保留对它的引用。
 */
class ConfigurationSearch(private val fragment: ConfigurationFragment) : SearchView.OnQueryTextListener {

    override fun onQueryTextChange(query: String): Boolean {
        // 搜索框里的字记进 ViewModel：旋转与进程重建后据此把搜索框和列表过滤恢复原样
        fragment.model.searchQuery = query
        // 输入了字说明搜索框是展开的（含旋转后恢复出来的）：返回键先收起它
        if (query.isNotEmpty()) {
            searchViewBackCallback?.isEnabled = true
            fragment.noteSearchPage()
        }
        if (query.isEmpty()) {
            // 清空作用到每个分组页：滑到别的页时搜索框失焦收起才发出这次清空，
            // selectedGroup 此时已是新页，只清当前页的话原页留着搜索词，之后每次
            // 整组重读都按它过滤
            for (page in fragment.childFragmentManager.fragments) {
                (page as? ProfileListFragment)?.adapter?.filter("")
            }
        } else {
            fragment.getCurrentGroupFragment()?.adapter?.filter(query)
        }
        return false
    }

    override fun onQueryTextSubmit(query: String): Boolean = false

    /** 给工具栏上的搜索框（若有）接上监听；onViewCreated 调用 */
    fun setup(searchView: SearchView?) {
        if (searchView != null) {
            searchView.setOnQueryTextListener(this)
            searchView.maxWidth = Int.MAX_VALUE

            searchView.setOnQueryTextFocusChangeListener { _, hasFocus ->
                // 旋转 / 重建时拆视图也会让它失焦：那不是用户收起搜索，别把要留给新视图的搜索词清掉
                if (!hasFocus && !leavingForRecreation()) {
                    cancelSearch(searchView)
                }
            }

            // 搜索框展开时返回键先收起它，而不是直接退出；收起后回调停用，
            // 返回交还给 MainActivity 的页面级处理
            val closeSearchOnBack = object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() = cancelSearch(searchView)
            }
            fragment.requireActivity().onBackPressedDispatcher
                .addCallback(fragment.viewLifecycleOwner, closeSearchOnBack)
            searchView.setOnSearchClickListener { closeSearchOnBack.isEnabled = true }
            searchView.setOnCloseListener {
                closeSearchOnBack.isEnabled = false
                false
            }
            searchViewBackCallback = closeSearchOnBack
        }
    }

    private fun leavingForRecreation() = fragment.activity?.isChangingConfigurations == true

    private var searchViewBackCallback: OnBackPressedCallback? = null

    private fun cancelSearch(searchView: SearchView) {
        searchView.onActionViewCollapsed()
        searchView.clearFocus()
        searchViewBackCallback?.isEnabled = false
    }
}
