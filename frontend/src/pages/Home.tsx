import { useCategories } from "@/src/context/CategoryProvider";
import { Link } from "react-router-dom";
import { Button } from "@/components/button";
import { ListFilter, Rss } from "lucide-react";
import { CategoryGrid } from "@/components/category-grid";
import { usePageTitle } from "@/hooks/use-page-title";
import { BUILD_LABEL } from "@/utils/buildInfo";

const HomePage = () => {
  const { rootCategories, loading, error, newestCategories } = useCategories();

  const intro = function() {
      return (
          <div>
              <h1 className="text-3xl font-bold">Josh Eckels</h1>
              <br/>
              <div>
                  Howdy and welcome to my personal web site, which exists primarily to share my photos.
                  I live in San Diego and work at <a href="https://labkey.com">LabKey</a>.
                  You can reach me at <a href="mailto:josh@jeckels.com">josh@jeckels.com</a>
              </div>
              <br/>
              <br/>
          </div>
      )
  }

  // Set the page title
  usePageTitle("Photos");

  if (loading || error) {
    return (
      <div className="container mx-auto py-10 px-4">
          {intro()}
        <div className="flex justify-center items-center min-h-[300px]">
            {loading && <div className="animate-pulse text-lg">Loading...</div>}
            {error && <div className="text-red-500">{error}</div>}
        </div>
      </div>
    )
  }

  return (
    <div className="container mx-auto py-10 px-4">
        {intro()}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 mb-8">
          <h1 className="text-3xl font-bold">Newest Photo Categories</h1>
          <div className="flex flex-wrap items-center gap-2">
              <Link to="/categoryList">
                  <Button variant="outline" className="flex items-center gap-2">
                      <ListFilter className="h-4 w-4" />
                      Browse all categories
                  </Button>
              </Link>
              <a href="/categoryRSS">
                  <Button variant="outline" className="flex items-center gap-2">
                      <Rss className="h-4 w-4" />
                      RSS feed
                  </Button>
              </a>
          </div>
      </div>
      <CategoryGrid categories={newestCategories} />
        <br/>
        <br/>
      <h1 className="text-3xl font-bold mb-8">All Photo Categories</h1>
      <CategoryGrid categories={rootCategories} />
      <footer className="mt-10 text-center text-xs text-gray-500">{BUILD_LABEL}</footer>
    </div>
  )
};

export default HomePage;